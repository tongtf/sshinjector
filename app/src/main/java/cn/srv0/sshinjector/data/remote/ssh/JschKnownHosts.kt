package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import android.util.Log
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileWriter
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 计算 SSH 主机密钥的 SHA-256 指纹 (OpenSSH 标准): "SHA256:<base64>"。
 * 文件级私有函数，KnownHostsManager、KnownHostsHostKeyRepository 与 JschSshClient 共用，避免逻辑重复。
 *
 * OpenSSH 公式: 对**原始 key blob 字节**做 SHA-256, digest 再 base64 (**无填充**) —
 * 与 `ssh-keygen -lf /etc/ssh/ssh_host_*.pub` 输出一致, UI 展示的指纹可与服务器侧带外对账。
 * (旧版曾对 base64(blob) 的 ASCII 做摘要 — 那个格式与 OpenSSH 不互通, 带外核对不可行;
 * 存量 DB/known_hosts 里的旧指纹由 [legacyFingerprintOfBlob] 兼容比对, 新写入一律用本公式。)
 * 用 java.util.Base64 (与 android.util.Base64 NO_WRAP 输出一致)，JVM 单测可直接断言。
 */
private fun computeFingerprint(hostKey: HostKey): String = fingerprintOfBlob(keyBlobOf(hostKey))

/** HostKey.getKey() = 公钥 base64; 非法输入兜底按 ASCII 字节 (仅防御, 生产不会发生)。 */
private fun keyBlobOf(hostKey: HostKey): ByteArray =
    try {
        Base64.getDecoder().decode(hostKey.getKey())
    } catch (_: Exception) {
        hostKey.getKey().toByteArray()
    }

/** SHA-256 指纹 (OpenSSH 标准): raw blob → SHA-256 → base64 无填充。 */
private fun fingerprintOfBlob(blob: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** 旧版非标指纹 (SHA256 over base64(blob) ASCII, 带填充): 仅供存量记录兼容比对, 勿用于新写入。 */
private fun legacyFingerprintOfBlob(blob: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(Base64.getEncoder().encodeToString(blob).toByteArray())
    return "SHA256:" + Base64.getEncoder().encodeToString(digest.digest())
}

/** 指纹比对: 新标准格式优先, 兼容旧版非标格式 (升级前入库的指纹)。 */
private fun fingerprintMatches(
    configured: String,
    blob: ByteArray,
): Boolean = configured == fingerprintOfBlob(blob) || configured == legacyFingerprintOfBlob(blob)

/**
 * SSH Host Key 管理工具
 * 使用 OpenSSH 兼容的 known_hosts 文件格式
 */
@Singleton
class KnownHostsManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val knownHostsFile = File(context.filesDir, "known_hosts")

        /**
         * 主机密钥**类型**的旁路记录。known_hosts 被删/损坏时仍要给 `hostKeyAlgorithms()` 提供
         * 已固定类型, 否则「DB 有指纹但类型未知」会按旧版 p256 优先 → 升级后新 TOFU 的
         * ed25519 服务器会协商出 p256 而 CHANGED (OCR 2026-12-09 复核发现)。
         * 只存类型, 不存密钥/指纹, 不参与任何认证判断。
         */
        private val knownHostsTypesFile = File(context.filesDir, "known_hosts_types")
        private val lock = Any()

        init {
            if (!knownHostsFile.exists()) {
                knownHostsFile.createNewFile()
            }
        }

        /** known_hosts 文件路径（HostKeyRepository.getKnownHostsRepositoryID 用）。 */
        val repositoryId: String
            get() = knownHostsFile.absolutePath

        /**
         * 保存主机密钥到 known_hosts 文件
         */
        fun saveHostKey(
            host: String,
            port: Int,
            hostKey: HostKey,
        ) {
            val fingerprint = computeFingerprint(hostKey)
            val keyType = hostKey.getType()
            // JSch HostKey.getKey() 返回公钥 base64 字符串
            val keyBytes = hostKey.getKey().toByteArray()
            val keyBlob = Base64.getEncoder().encodeToString(keyBytes)
            val line = "$host,$port $keyType $keyBlob $fingerprint\n"

            synchronized(lock) {
                // 移除旧记录
                val lines = knownHostsFile.readText().lines().filter { !it.startsWith("$host,$port ") }
                FileWriter(knownHostsFile).use { writer ->
                    lines.forEach { writer.write("$it\n") }
                    writer.write(line)
                }
                writeHostTypeLocked(host, port, keyType)
            }
            Log.d("KnownHosts", "Saved host key for $host:$port ($fingerprint)")
        }

        /**
         * 删除指定主机的已存记录（服务器重装导致 key 变更时调用）
         * @return true 如果确实存在并删除了记录
         */
        fun removeHostKey(
            host: String,
            port: Int,
        ): Boolean {
            val prefix = "$host,$port "
            synchronized(lock) {
                val lines = knownHostsFile.readText().lines()
                val kept = lines.filter { !it.startsWith(prefix) }
                if (kept.size == lines.size) return false
                FileWriter(knownHostsFile).use { writer ->
                    kept.forEach { writer.write("$it\n") }
                }
                removeHostTypeLocked(host, port)
            }
            Log.d("KnownHosts", "Removed host key for $host:$port")
            return true
        }

        /**
         * 获取存储的主机指纹
         */
        fun getStoredFingerprint(
            host: String,
            port: Int,
        ): String? {
            val line = findHostLine(host, port)
            return line?.let { extractFingerprint(it) }
        }

        /**
         * 读取已存主机密钥，供 HostKeyRepository.getHostKey 的 @revoked 检查；行损坏返回 null。
         * 行内 key 字段为 base64(base64(blob)) 双重编码（历史格式），解两次还原原始 blob。
         */
        fun getStoredHostKey(
            host: String,
            port: Int,
        ): HostKey? {
            val line = findHostLine(host, port) ?: return null
            val parts = line.split(" ")
            if (parts.size < 3) return null
            return try {
                val blob = Base64.getDecoder().decode(Base64.getDecoder().decode(parts[2]))
                HostKey(host, blob)
            } catch (_: Exception) {
                null
            }
        }

        /**
         * 已固定主机密钥的类型: 优先从 known_hosts 行解析; 文件被删/损坏时回退到类型旁路表。
         * 只供 `server_host_key` 提案排序使用, 不参与指纹比对 (比对仍以 blob/指纹为准)。
         */
        fun getStoredHostKeyType(
            host: String,
            port: Int,
        ): String? {
            getStoredHostKey(host, port)?.getType()?.let { return it }
            return synchronized(lock) {
                if (!knownHostsTypesFile.exists()) return null
                knownHostsTypesFile
                    .readText()
                    .lines()
                    .firstOrNull { it.startsWith("$host,$port ") }
                    ?.substringAfter(' ')
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        }

        /** best-effort: 旁路表写失败不能让 TOFU 落盘失败; 缺失时退回旧版保守顺序。 */
        private fun writeHostTypeLocked(
            host: String,
            port: Int,
            keyType: String,
        ) {
            try {
                val prefix = "$host,$port "
                val kept =
                    if (knownHostsTypesFile.exists()) {
                        knownHostsTypesFile.readLines().filterNot { it.startsWith(prefix) }
                    } else {
                        emptyList()
                    }
                knownHostsTypesFile.writeText((kept + "$prefix$keyType").joinToString("\n", postfix = "\n"))
            } catch (e: Exception) {
                Log.w("KnownHosts", "save host key type failed for $host:$port: ${e.message}")
            }
        }

        private fun removeHostTypeLocked(
            host: String,
            port: Int,
        ) {
            try {
                if (!knownHostsTypesFile.exists()) return
                val prefix = "$host,$port "
                val kept = knownHostsTypesFile.readLines().filterNot { it.startsWith(prefix) }
                knownHostsTypesFile.writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"))
            } catch (e: Exception) {
                Log.w("KnownHosts", "remove host key type failed for $host:$port: ${e.message}")
            }
        }

        /**
         * 读取匹配 (host, port) 的 known_hosts 行。
         *
         * **只有"文件不存在"才返回 null** (= 正常首连, 可以 TOFU)。文件存在却读不出来
         * (目录、I/O 错误、权限异常…) 必须**原样抛出**, 由 [KnownHostsHostKeyRepository.check]
         * 一路冒泡中止 KEX。旧实现 catch-all 返回 null, 会把"主机已固定但记录读不出来"
         * 伪装成"陌生主机" —— 静默重新 TOFU、改写 known_hosts 并放行, 等于指纹固定被无声绕过。
         * 写路径持 lock 做 truncate+rewrite, 3 条会话并行 KEX 时读与 TOFU 写入是常态, 所以读也持锁。
         */
        private fun findHostLine(
            host: String,
            port: Int,
        ): String? =
            synchronized(lock) {
                if (!knownHostsFile.exists()) return null
                knownHostsFile.readText().lines().firstOrNull { it.startsWith("$host,$port ") }
            }

        private fun extractFingerprint(line: String): String {
            // 格式: host,port keytype base64key SHA256:fingerprint
            return line.split(" ").last()
        }
    }

/**
 * JSch HostKeyRepository 适配器：主机密钥校验发生在 KEX 内、userauth 之前
 * （Session.checkHost，StrictHostKeyChecking=yes 时校验不过 connect() 直接失败）。
 *
 * - 构造时绑定 (host, port)：JSch 对非 22 端口传入 "[host]:port" 形式的 chost，
 *   绑定值规避解析歧义，与 KnownHostsManager 的 "host,port" 键一致。
 * - shkc=yes 下 JSch 对 NOT_INCLUDED 直接抛异常、不会自动 add——TOFU 保存必须在 check() 内完成。
 * - 配置了 hostKeyFingerprint 时指纹为权威比对（匹配才 OK，否则 CHANGED）。
 */
internal class KnownHostsHostKeyRepository(
    private val knownHosts: KnownHostsManager,
    private val host: String,
    private val port: Int,
    private val expectedFingerprint: String?,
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
        val fingerprint =
            try {
                computeFingerprint(HostKey(host, HostKey.GUESS, key))
            } catch (_: Exception) {
                return HostKeyRepository.NOT_INCLUDED
            }
        val expected = expectedFingerprint
        if (!expected.isNullOrEmpty()) {
            // 兼容旧版非标指纹: 升级前配置的指纹仍按旧公式比对, 避免存量服务器全部 CHANGED
            return if (fingerprintMatches(expected, key)) HostKeyRepository.OK else HostKeyRepository.CHANGED
        }
        val stored = knownHosts.getStoredFingerprint(host, port)
        if (stored == null) {
            // TOFU：首连保存并信任；JSch 不会代为 add，必须在本函数内落盘
            saveTofu(key, fingerprint)
            return HostKeyRepository.OK
        }
        return if (fingerprintMatches(stored, key)) HostKeyRepository.OK else HostKeyRepository.CHANGED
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

    private fun saveTofu(
        key: ByteArray,
        fingerprint: String,
    ) {
        try {
            knownHosts.saveHostKey(host, port, HostKey(host, HostKey.GUESS, key))
            onFirstTrust(fingerprint)
            // 首连静默 TOFU 的用户可见面: 指纹与服务器 ssh-keygen -lf 输出一致, 可带外核对
            appLog(
                "主机密钥首次信任 · $host:$port — $fingerprint（请与服务器 ssh-keygen -lf 核对）",
                LogLevel.INFO,
            )
        } catch (e: Exception) {
            Log.w("KnownHosts", "TOFU save failed for $host:$port: ${e.message}")
            VpnController.appLogThrottled(
                "主机密钥固定失败 · $host:$port — ${e.message}",
                level = LogLevel.WARNING,
                throttleKey = "主机密钥固定失败",
            )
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
