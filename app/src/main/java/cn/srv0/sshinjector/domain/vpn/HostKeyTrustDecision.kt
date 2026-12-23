@file:Suppress("MatchingDeclarationName") // 判定核心由多个小类型组成, 文件名是概念名而非某个具体类型

package cn.srv0.sshinjector.domain.vpn

/**
 * 主机密钥信任判定的结果 (纯策略, 由 [decideHostKeyTrust] 产出)。
 *
 * 与 JSch `HostKeyRepository` 的返回值一一对应 (由接线层映射, 本文件不依赖 JSch):
 * [TRUSTED] → OK; [CHANGED] / [REJECTED] → 中止 KEX; [NEEDS_CONFIRMATION] → 先向用户确认。
 */
enum class HostKeyTrust {
    /** 已有可信记录与呈现的密钥一致, 或用户刚显式确认: 继续 KEX。 */
    TRUSTED,

    /** 已有记录但对不上, 或记录损坏: 中止并提示"密钥已变更/记录损坏", 绝不进入确认流程。 */
    CHANGED,

    /** 完全未知且有 UI: 等用户带外核对指纹后确认 (有界等待/超时由接线层负责)。 */
    NEEDS_CONFIRMATION,

    /** 完全未知但无 UI, 或用户拒绝: 拒绝连接 (fail closed, 绝不静默 TOFU)。 */
    REJECTED,
}

/** 用户对本次呈现的主机密钥的确认结果; [NONE] = 还没问过或还没决定。 */
enum class HostKeyConfirmation {
    /** 用户核对指纹后点了「信任并连接」。 */
    APPROVED,

    /** 用户拒绝/取消, 或等待超时后由门断言为拒绝。 */
    REJECTED,

    /** 尚无决定 (调用方还没发起确认, 或确认仍在等待)。 */
    NONE,
}

/**
 * 一次 KEX 中服务器出示的主机密钥, 只含展示与判定所需字段 (**不含密钥材料**)。
 * [host]/[port]/[keyType] 只用于 UI 与日志; 判定只比较 [fingerprintSha256]。
 */
data class HostKeyPresentation(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprintSha256: String,
)

/**
 * 主机密钥信任的唯一判定核心 (纯逻辑, 无 Android/JSch/存储依赖; 接线层负责读写与 UI)。
 *
 * 背景: 旧实现在「DB 无指纹 + known_hosts 无记录」时直接 TOFU 落盘并放行, 用户没有任何确认点。
 * JSch 在 `StrictHostKeyChecking=yes` 下对非 OK 结果直接抛异常、从不调用 `add()`, 所以
 * 「放行 / 保存信任」只能发生在判定内部; 抽成纯函数才能逐条钉住下面的分支。
 *
 * 判定表 (自上而下, 先命中先返回):
 *
 * 1. 呈现指纹为空/空白 → [HostKeyTrust.CHANGED] (无法识别的密钥, 不提示);
 * 2. known_hosts 行畸形 → [HostKeyTrust.CHANGED] (fail closed, 先于 DB);
 * 3. DB 指纹存在且 ≠ 呈现 → [HostKeyTrust.CHANGED];
 * 4. known_hosts 指纹存在且 ≠ 呈现 → [HostKeyTrust.CHANGED];
 * 5. DB 或 known_hosts 有记录 (且存在的记录都 = 呈现) → [HostKeyTrust.TRUSTED];
 * 6. 无记录且无 UI → [HostKeyTrust.REJECTED] (绝不挂着等);
 * 7. 无记录 + [HostKeyConfirmation.APPROVED] → [HostKeyTrust.TRUSTED];
 * 8. 无记录 + [HostKeyConfirmation.REJECTED] → [HostKeyTrust.REJECTED];
 * 9. 无记录 + [HostKeyConfirmation.NONE] → [HostKeyTrust.NEEDS_CONFIRMATION]。
 *
 * 不变量:
 * - **任一来源已有记录就永不进入确认** (3-5): 只有完全未知才可能提示, 否则一次确认就能把
 *   "已固定的主机被换掉"洗成"新主机"。
 * - **两条记录都必须等于呈现** (3+4): DB 与文件并存但不等 = 冲突, 不自动选边。
 * - **确认不能覆盖记录**: APPROVED 只影响无记录分支, 对 3/4 行无影响。
 * - **无 UI 优先于确认** (6 在 7 之前): 批准只在 UI 存活的请求周期内有效, 过期批准按 fail closed。
 *
 * 空/空白指纹的规范化 (统一 `trim` 后比较, 区分大小写):
 * - `dbFingerprint` 空白 = 没有 DB 钉 (与现有 `isNullOrEmpty()` 语义一致);
 * - `knownHostsFingerprint` 空白 = 没有文件记录; `knownHostsLineMalformed=true` 时按畸形行处理;
 * - `presentation.fingerprintSha256` 空白 = 无法识别的呈现密钥 → CHANGED (绝不提示)。
 *
 * @param dbFingerprint `servers.hostKeyFingerprint` (可能是旧版非标公式, 这里只做相等比较)
 * @param knownHostsFingerprint known_hosts 行尾指纹; 行不存在传 null
 * @param knownHostsLineMalformed 行存在但 key/类型/指纹不可解析 (`StoredFingerprint.Malformed`)
 * @param confirmation 用户对本次呈现密钥的确认结果
 * @param uiAvailable 当前能否真的向用户展示确认对话框 (MainActivity onStart/onStop 维护)
 */
@Suppress("LongParameterList") // 设计 §5 固定的 6 参判定核心; 收进 config 对象只是把同一份字段换个地方写
internal fun decideHostKeyTrust(
    presentation: HostKeyPresentation,
    dbFingerprint: String?,
    knownHostsFingerprint: String?,
    knownHostsLineMalformed: Boolean,
    confirmation: HostKeyConfirmation,
    uiAvailable: Boolean,
): HostKeyTrust {
    // 空/空白指纹先规范化: 比较统一 trim, 之后区分大小写 (base64 载荷大小写敏感)。
    val presented = presentation.fingerprintSha256.trim()
    val pinned = dbFingerprint?.trim().orEmpty()
    val stored = knownHostsFingerprint?.trim().orEmpty()
    // 任一来源有记录 = 已固定: 一旦固定, 下面的确认分支永不可达。
    val hasRecord = pinned.isNotEmpty() || stored.isNotEmpty()
    return when {
        presented.isEmpty() -> HostKeyTrust.CHANGED
        knownHostsLineMalformed -> HostKeyTrust.CHANGED
        pinned.isNotEmpty() && pinned != presented -> HostKeyTrust.CHANGED
        stored.isNotEmpty() && stored != presented -> HostKeyTrust.CHANGED
        hasRecord -> HostKeyTrust.TRUSTED
        !uiAvailable -> HostKeyTrust.REJECTED
        else ->
            when (confirmation) {
                HostKeyConfirmation.APPROVED -> HostKeyTrust.TRUSTED
                HostKeyConfirmation.REJECTED -> HostKeyTrust.REJECTED
                HostKeyConfirmation.NONE -> HostKeyTrust.NEEDS_CONFIRMATION
            }
    }
}
