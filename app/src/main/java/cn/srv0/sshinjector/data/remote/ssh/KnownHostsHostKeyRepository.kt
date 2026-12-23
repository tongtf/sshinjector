package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.HostKeyConfirmation
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import cn.srv0.sshinjector.domain.vpn.HostKeyTrust
import cn.srv0.sshinjector.domain.vpn.decideHostKeyTrust
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.runBlocking

/**
 * JSch HostKeyRepository 适配器：主机密钥校验发生在 KEX 内、userauth 之前
 * （Session.checkHost，StrictHostKeyChecking=yes 时校验不过 connect() 直接失败）。
 *
 * - 构造时绑定 (host, port)：JSch 对非 22 端口传入 "[host]:port" 形式的 chost，
 *   绑定值规避解析歧义，与 KnownHostsManager 的 "host,port" 键一致。
 * - shkc=yes 下 JSch 对 NOT_INCLUDED 直接抛异常、不会自动 add。
 * - 判定统一走 `decideHostKeyTrust` (domain/vpn): DB 指纹与文件记录都是固定值,
 *   任一不匹配 / 行损坏都 CHANGED; 只有**完全未知**才可能进入用户确认。
 * - 确认经 [hostKeyTrust] (进程级协调器: 同 host:port 合并、异指纹冲突、有界超时);
 *   **批准且真正写入后**才回调 onFirstTrust, 拒绝/超时/取消一律零写入 (绝不静默 TOFU)。
 * - DB 指纹命中而 known_hosts 没有该 host:port 的记录时把呈现的密钥回填文件 (含类型旁路表,
 *   见 [healIfAbsent]): 只写一次, 写失败只记 WARNING, 判定仍是 OK (DB 已核实密钥)。
 */
internal class KnownHostsHostKeyRepository(
    private val knownHosts: KnownHostsManager,
    private val host: String,
    private val port: Int,
    private val expectedFingerprint: String?,
    /**
     * 首次信任确认入口 (null = 无确认界面: 未知主机直接拒绝, 绝不静默 TOFU)。
     * 生产由 `HostKeyTrustModule` 提供进程级单例。
     */
    private val hostKeyTrust: HostKeyTrustCoordinator? = null,
    /**
     * 应用内日志出口 (默认 = [VpnController.appLog], 测试可注入捕获)。
     * 首次信任是低频生命周期事件, 用 [VpnController.appLog] 默认键、不加节流。
     */
    private val appLog: (message: String, level: LogLevel) -> Unit = { message, level ->
        VpnController.appLog(message, level)
    },
    private val onFirstTrust: (fingerprint: String) -> Unit = {},
) : HostKeyRepository {
    override fun check(
        chost: String,
        key: ByteArray,
    ): Int {
        // 先验证 blob 结构合法 (HostKey 构造失败 = 畸形密钥, 拒绝而非 TOFU 放行)
        val hostKey =
            try {
                HostKey(host, HostKey.GUESS, key)
            } catch (_: Exception) {
                return HostKeyRepository.NOT_INCLUDED
            }
        val fingerprint = computeFingerprint(hostKey)
        val presentation = HostKeyPresentation(host, port, hostKey.getType(), fingerprint)
        // 文件存在但读不出来仍原样冒泡 (既有 fail-closed 语义): 绝不能当陌生主机。
        val stored = knownHosts.getStoredFingerprintState(host, port)

        fun decide(confirmation: HostKeyConfirmation): HostKeyTrust =
            decideHostKeyTrust(
                presentation = presentation,
                dbFingerprint = comparableFingerprint(expectedFingerprint, key, fingerprint),
                knownHostsFingerprint =
                    comparableFingerprint((stored as? StoredFingerprint.Present)?.fingerprint, key, fingerprint),
                knownHostsLineMalformed = stored is StoredFingerprint.Malformed,
                confirmation = confirmation,
                uiAvailable = hostKeyTrust != null,
            )

        val initial = decide(HostKeyConfirmation.NONE)
        if (initial != HostKeyTrust.NEEDS_CONFIRMATION) {
            if (initial == HostKeyTrust.CHANGED && stored is StoredFingerprint.Malformed) logMalformed(stored)
            if (initial == HostKeyTrust.REJECTED) logRejected("无确认界面")
            if (initial == HostKeyTrust.TRUSTED) healIfAbsent(key, hostKey, fingerprint, stored)
            return when (initial) {
                HostKeyTrust.TRUSTED -> HostKeyRepository.OK
                HostKeyTrust.CHANGED -> HostKeyRepository.CHANGED
                else -> HostKeyRepository.NOT_INCLUDED
            }
        }

        val coordinator = hostKeyTrust ?: return HostKeyRepository.NOT_INCLUDED
        val outcome = requestConfirmation(coordinator, presentation)
        val confirmation =
            if (outcome is HostKeyTrustOutcome.Approved) HostKeyConfirmation.APPROVED else HostKeyConfirmation.REJECTED
        return when (decide(confirmation)) {
            HostKeyTrust.TRUSTED -> {
                // 同组并行等待者只有一个真正写文件: 其余重读记录, 匹配即 OK。
                val saved = knownHosts.saveIfAbsent(host, port, hostKey)
                if (saved != null) {
                    onFirstTrust(saved)
                    // 显式信任后的用户可见面: 指纹与服务器 ssh-keygen -lf 输出一致, 可带外核对
                    appLog(
                        "主机密钥首次信任 · $host:$port — $saved（请与服务器 ssh-keygen -lf 核对）",
                        LogLevel.INFO,
                    )
                }
                when (val after = knownHosts.getStoredFingerprintState(host, port)) {
                    is StoredFingerprint.Present ->
                        if (fingerprintMatches(after.fingerprint, key)) {
                            HostKeyRepository.OK
                        } else {
                            HostKeyRepository.CHANGED
                        }
                    else -> HostKeyRepository.CHANGED
                }
            }
            HostKeyTrust.CHANGED -> HostKeyRepository.CHANGED
            HostKeyTrust.REJECTED, HostKeyTrust.NEEDS_CONFIRMATION -> {
                logRejected(rejectReasonText(outcome))
                HostKeyRepository.NOT_INCLUDED
            }
        }
    }

    override fun add(
        hostkey: HostKey,
        ui: UserInfo?,
    ) {
        val (h, p) = parseChost(hostkey.getHost())
        knownHosts.saveHostKey(h, p, hostkey)
    }

    override fun remove(
        chost: String,
        type: String,
    ) {
        knownHosts.removeHostKey(host, port)
    }

    override fun remove(
        chost: String,
        type: String,
        key: ByteArray?,
    ) {
        knownHosts.removeHostKey(host, port)
    }

    override fun getKnownHostsRepositoryID(): String = knownHosts.repositoryId

    override fun getHostKey(): Array<HostKey> {
        val key = knownHosts.getStoredHostKey(host, port) ?: return emptyArray()
        return arrayOf(key)
    }

    override fun getHostKey(
        chost: String?,
        type: String?,
    ): Array<HostKey> {
        val key = knownHosts.getStoredHostKey(host, port) ?: return emptyArray()
        return if (type == null || key.getType() == type) arrayOf(key) else emptyArray()
    }

    /**
     * 把存量记录换算成可与本次呈现直接比较的形式。
     *
     * 判定核心只做字符串相等, 而旧版指纹用的是非标公式 (SHA256 over base64(blob)):
     * 若该值按旧公式匹配本次密钥, 就换成标准呈现值让核心判「相等」; 不匹配则原样保留
     * (核心会判 CHANGED)。新标准格式本来就等于呈现值, 不受影响。
     */
    private fun comparableFingerprint(
        stored: String?,
        key: ByteArray,
        presented: String,
    ): String? {
        if (stored.isNullOrEmpty()) return null
        return if (fingerprintMatches(stored, key)) presented else stored
    }

    /**
     * 指纹 token 的等价口径 (与服务器编辑页 `sameFingerprint` 一致): 先去首尾空白, 再去 base64 填充 `=`。
     *
     * 旧版非标 token 是带填充的 base64, 同一 digest 的标准写法 (无填充) 与它只差尾部 `=`,
     * 裸不等比较会把"同一密钥的两种写法"误报成「不同指纹」。载荷大小写敏感 (base64 语义),
     * 不做其它归一; 归一结果只用于相等判断, 日志永远打印原文。
     */
    private fun sameFingerprintToken(
        a: String,
        b: String,
    ): Boolean = a.trim().trimEnd('=') == b.trim().trimEnd('=')

    /**
     * DB↔文件回填: DB 指纹已核实本次呈现的密钥、而 known_hosts 没有该 host:port 的记录时,
     * 把呈现的主机密钥写回文件 (连同类型旁路表)。
     *
     * 只回填、绝不覆盖: 复用 [KnownHostsManager.saveIfAbsent] (文件锁内二次复查, 已有记录含损坏行
     * 一概不碰), 所以并发 KEX 里只有一个等待者真正写入、也只有它记 INFO。**失败不改变判定**:
     * DB 已经把密钥固定住, 文件只是冗余锚点, 因此记一条 WARNING 后仍按 OK 放行; 每次 check
     * 最多尝试一次, 不重试不自旋 (下次连接自然再试)。
     *
     * `saveIfAbsent` 返回 null 本身有歧义 (同指纹已被并发写入 / 不同指纹 / 损坏行 / 写被跳过),
     * 所以只读重查一次并归因 ([reportHealSkipped]) —— **绝不因此再写第二次**。
     */
    private fun healIfAbsent(
        key: ByteArray,
        hostKey: HostKey,
        presented: String,
        stored: StoredFingerprint,
    ) {
        if (stored != StoredFingerprint.Absent) return
        val pinned = comparableFingerprint(expectedFingerprint, key, presented) ?: return
        if (pinned != presented) return
        try {
            if (knownHosts.saveIfAbsent(host, port, hostKey) != null) {
                appLog("已回填主机指纹到 known_hosts · $host:$port", LogLevel.INFO)
            } else {
                reportHealSkipped(presented)
            }
        } catch (e: Exception) {
            appLog(
                "主机指纹回填 known_hosts 失败 · $host:$port — ${e.message}; DB 指纹已核实, 本次连接继续",
                LogLevel.WARNING,
            )
        }
    }

    /**
     * [KnownHostsManager.saveIfAbsent] 返回 null 之后的**只读**归因 (不再写):
     * - 重查为同指纹 ([sameFingerprintToken] 的等价口径) → 另一个等待者刚写入同一密钥, 不记日志;
     * - 不同指纹 → WARNING (两个值都按**原文**打印, 不打印归一后的形式), 记录绝不会被本栈覆盖;
     * - 损坏行 / 仍是空 → 各自一条 WARNING。
     *
     * 重查只是一次快照 (与写入不在同一临界区), 期间记录仍可能再变; 任何结果都不改变判定,
     * 调用方已按 DB 指纹返回 OK。
     */
    private fun reportHealSkipped(presented: String) {
        val after =
            try {
                knownHosts.getStoredFingerprintState(host, port)
            } catch (e: Exception) {
                appLog("回填未生效 · $host:$port — 复查读取失败: ${e.message}", LogLevel.WARNING)
                return
            }
        when (after) {
            is StoredFingerprint.Present -> {
                if (sameFingerprintToken(after.fingerprint, presented)) return
                appLog(
                    "known_hosts 已存在不同指纹，未覆盖 · $host:$port" +
                        " — 已有 ${after.fingerprint} / 本次呈现 $presented",
                    LogLevel.WARNING,
                )
            }
            is StoredFingerprint.Malformed ->
                appLog("known_hosts 记录损坏，未回填 · $host:$port", LogLevel.WARNING)
            StoredFingerprint.Absent ->
                appLog("回填未生效 · $host:$port", LogLevel.WARNING)
        }
    }

    /** 在 KEX 线程上有界等待确认 (超时/合并/冲突由 coordinator 负责), 失败一律按拒绝收尾。 */
    private fun requestConfirmation(
        coordinator: HostKeyTrustCoordinator,
        presentation: HostKeyPresentation,
    ): HostKeyTrustOutcome? =
        try {
            runBlocking { coordinator.request(presentation) }
        } catch (e: Exception) {
            Log.w("KnownHosts", "host key confirmation failed for $host:$port: ${e.message}")
            null
        }

    /** 行存在但指纹解析不了: 绝不能按「陌生主机」重新 TOFU (会静默覆盖固定值)。 */
    private fun logMalformed(stored: StoredFingerprint.Malformed) {
        // CHANGED 在 StrictHostKeyChecking=yes 下直接中止 KEX; 用户可在服务器编辑页
        // 「重置主机指纹」显式清除记录后重新信任。
        appLog(
            "主机密钥记录损坏 · $host:$port — ${stored.reason}; 已拒绝连接, 请在服务器编辑页重置主机指纹",
            LogLevel.ERROR,
        )
    }

    /** 未确认的失败: 静态节流键, 动态 host 不进键 (否则 3 条会话 = 3 个键, 节流失效)。 */
    private fun logRejected(reason: String) {
        VpnController.appLogThrottled(
            "主机密钥未确认 · $host:$port — $reason; 已拒绝连接",
            level = LogLevel.WARNING,
            throttleKey = "主机密钥未确认",
        )
    }

    private fun rejectReasonText(outcome: HostKeyTrustOutcome?): String =
        when (outcome) {
            null -> "确认过程失败"
            is HostKeyTrustOutcome.Approved -> "已批准"
            is HostKeyTrustOutcome.Cancelled -> "连接已断开"
            is HostKeyTrustOutcome.Rejected ->
                when (outcome.reason) {
                    HostKeyRejectReason.USER -> "用户拒绝"
                    HostKeyRejectReason.UI_UNAVAILABLE -> "无确认界面"
                    HostKeyRejectReason.CONFLICT -> "同一主机给出不同的主机密钥"
                    HostKeyRejectReason.TIMEOUT -> "等待确认超时"
                }
        }

    /** chost 可能为 "[host]:port"（非 22 端口）——剥壳取裸 host/port，裸名回退绑定端口。 */
    private fun parseChost(chost: String): Pair<String, Int> {
        if (chost.startsWith("[")) {
            val sep = chost.indexOf("]:")
            if (sep > 1) {
                chost.substring(sep + 2).toIntOrNull()?.let { return chost.substring(1, sep) to it }
            }
        }
        return chost to port
    }
}
