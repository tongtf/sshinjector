package cn.srv0.sshinjector.data.remote.ssh

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.security.MessageDigest
import java.util.Base64

/**
 * known_hosts **v2** 私有格式的纯 JVM 编解码器 (无 Android / JSch / 存储依赖)。
 *
 * ## 文件布局
 *
 * 首个非空行必须是 [V2_HEADER] (`# sshinjector known_hosts v2`); 其后每行一条记录, 空行忽略:
 *
 * ```
 * <host>,<port> <keyType> <base64(blob)> <SHA256:...>
 * ```
 *
 * - `host,port` 与 `KnownHostsManager` 的查找键一致 (不是 OpenSSH 的 `[host]:port`), IPv6 原样。
 * - `keyType` 如 `ssh-ed25519`; `blob` 是下方二进制条目, **单次** base64 (v1 的 key 是双重 base64)。
 * - 指纹 = OpenSSH 标准公式: SHA-256 over **原始 key blob**, base64 无填充, 前缀 `SHA256:`
 *   (与 `ssh-keygen -lf` 一致, 可带外核对)。
 *
 * Blob (大端): `u8 version=2`, `u16 hostLen + host UTF-8`, `u16 port`, `u16 typeLen + keyType`,
 * `u32 keyLen + keyBlob`。host/port/keyType 在明文行与 blob 里**各存一次是故意的**: 明文前缀让
 * 旧版读取器 (`getStoredFingerprintState` 只看行尾指纹) 在回滚后仍能认出记录, blob 才是判定真源;
 * 两者不一致 = 损坏, fail closed。未知 version / 末尾多余字节 / 截断 / 越界长度一律拒绝。
 *
 * ## 规范化与冲突策略
 *
 * - 写出: 按 `(host, port)` 升序、每 host:port 至多一条、单空格、末尾换行。
 * - 读入: 同一 host:port 多次出现 = **last-wins** (旧写入器总把最新行追加在末尾), 被覆盖的行
 *   以 [V2Issue] 报告, 不静默消失。
 * - 解析不了的行 (坏 base64 / 截断 / 端口越界 / 指纹不匹配 / 重复…) 原样保存在
 *   [V2DecodeResult.Parsed.issues]; 迁移时经 [encode] 的 `preservedLines` 原样写回。它们必须
 *   继续让 check() 走 CORRUPT → CHANGED, 绝不因迁移降级成"陌生主机"。保留行只要求单行非空:
 *   decode 能产出的形态 (正文里的第二个版本头、含 `\r`/NUL 的行) encode 都接受, 详见 [encode]。
 *
 * ## 迁移与原子写契约
 *
 * 1. 只读路径绝不改写文件; 是否迁移只看 [isV2] (false = v1/空文件, 交给 legacy reader)。
 * 2. 迁移 = 复制 `known_hosts.bak-v1` → [decode] → 可解析行转 v2、坏行原样保留 → [encode] →
 *    既有 `atomicWriteText` (同目录临时文件 + flush + fsync + ATOMIC_MOVE) 一次性替换; 任一失败
 *    保留原文件并记 WARNING, 绝不留半截文件。
 * 3. 幂等: 已有 [V2_HEADER] 不再迁移; decode→encode 字节稳定 (entries 已排序, issues 按行号排序)。
 *
 * ## 向后兼容
 *
 * - v2 读 v1: 无 [V2_HEADER] → [V2DecodeResult.NotV2], legacy 读取器处理双重 base64。
 * - v1 读 v2: 明文前缀让旧 `findHostLine` 仍命中, 行尾是合法 `SHA256:` 指纹, 旧 `check()` 按
 *   指纹相等放行; `getStoredHostKey()` 因 blob 首字节是控制字符必然双重解码失败返回 null, 类型靠
 *   `known_hosts_types` 旁路表。**完整回退仍需恢复 `known_hosts.bak-v1`** (旧 `saveHostKey` 会按
 *   前缀覆盖 v2 行)。
 * - v2 不再写双重 base64; 要与旧版互通的调用方必须走迁移, 不要直接写 v2 行。
 */
internal object KnownHostsV2Codec {
    /** v2 文件首行 (允许前导空行)。没有它 = v1 或空文件, 由 legacy reader 负责。 */
    const val V2_HEADER: String = "# sshinjector known_hosts v2"

    /** 条目 blob 的格式版本; 不认识的版本一律按损坏处理 (fail closed)。 */
    private const val ENTRY_VERSION = 2
    private const val SHA256_PREFIX = "SHA256:"

    /** `host,port type blob fingerprint` 四字段 (与 v1 同形, 见 KDoc)。 */
    private const val ENTRY_FIELDS = 4
    private const val MIN_PORT = 1
    private const val MAX_PORT = 65535
    private const val MAX_HOST_CHARS = 255
    private const val MAX_KEY_TYPE_CHARS = 64
    private const val MAX_KEY_BLOB_BYTES = 64 * 1024
    private const val MAX_LINE_CHARS = 128 * 1024

    /** 首个非空行是否版本头 (空文本 = 空文件 = 不是 v2)。 */
    fun isV2(text: String): Boolean = linesOf(text).firstOrNull { it.isNotBlank() } == V2_HEADER

    /** OpenSSH 标准指纹: SHA-256 over 原始 key blob → base64 无填充, 前缀 `SHA256:`。 */
    fun fingerprintOf(keyBlob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
        return SHA256_PREFIX + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * 序列化成完整的 v2 文件文本。
     *
     * @param entries 记录 (内部排序; 重复 host:port 直接拒绝, 由调用方决定保留哪条)
     * @param preservedLines 原样保留的不可解析行 (迁移时来自 [V2DecodeResult.Parsed.issues]),
     *   只要求单行非空文本。**decode 能产出的任何行都必须能写回**, 因此含 `\r`/NUL 的行与
     *   [V2_HEADER] 本身都接受:
     *   - 与 [V2_HEADER] 相同的行写在正文里: decode 只把**首个**非空行当版本头,
     *     所以它下次仍是一条 issue (行号后移), 不会被当成新文件头, 也不会吞掉后续记录;
     *   - 含 `\r` 的行原样写出; decode 每行去掉**一个**行尾 `\r` (CRLF 归一化), 所以行尾 `\r`
     *     下次会少一个 (中间/连续多个 `\r` 不受影响), 这是既有换行语义而不是丢弃整行。
     *   若它本身能解析, 下次 decode 会被当成记录而不是 issue。
     * @throws IllegalArgumentException 字段非法 / 指纹与 key 不符 / 重复 host:port /
     *   保留行为空白或多行
     */
    fun encode(
        entries: List<V2Entry>,
        preservedLines: List<String> = emptyList(),
    ): String {
        val sorted = entries.sortedWith(compareBy({ it.host }, { it.port }))
        sorted.forEach(::validateForEncode)
        sorted.zipWithNext().forEach { (previous, next) ->
            require(previous.host != next.host || previous.port != next.port) {
                "重复的 host:port: ${next.host}:${next.port} (调用方必须先决定保留哪条)"
            }
        }
        preservedLines.forEach { line ->
            require(line.isNotBlank() && '\n' !in line) { "保留行必须是单行非空文本: $line" }
        }
        return buildString {
            append(V2_HEADER).append('\n')
            sorted.forEach { append(encodeLine(it)).append('\n') }
            preservedLines.forEach { append(it).append('\n') }
        }
    }

    /**
     * 解析 v2 文件文本。
     *
     * 没有版本头 → [V2DecodeResult.NotV2] (v1 / 空文件, 本类不碰)。有版本头时每一行都会被归类:
     * 记录、被覆盖的重复行、或原样保留的 issue, **不存在被静默丢弃的行**。
     */
    fun decode(text: String): V2DecodeResult {
        val lines = linesOf(text)
        val headerIndex = lines.indexOfFirst { it.isNotBlank() }
        val firstLine = if (headerIndex >= 0) lines[headerIndex] else null
        if (firstLine != V2_HEADER) return V2DecodeResult.NotV2(firstLine)

        val issues = mutableListOf<V2Issue>()
        val kept = LinkedHashMap<Pair<String, Int>, IndexedEntry>()
        val body = lines.withIndex().drop(headerIndex + 1).filter { it.value.isNotBlank() }
        for ((index, line) in body) {
            val lineNumber = index + 1
            if (line.length > MAX_LINE_CHARS) {
                issues += V2Issue(lineNumber, line, V2IssueKind.MALFORMED, "行过长 (上限 $MAX_LINE_CHARS 字符)")
            } else {
                when (val parsed = parseEntryLine(line)) {
                    is EntryParse.Invalid -> issues += V2Issue(lineNumber, line, parsed.kind, parsed.reason)
                    is EntryParse.Valid -> {
                        val key = parsed.entry.host to parsed.entry.port
                        val previous = kept.put(key, IndexedEntry(parsed.entry, lineNumber, line))
                        if (previous != null) {
                            issues +=
                                V2Issue(
                                    previous.lineNumber,
                                    previous.line,
                                    V2IssueKind.DUPLICATE,
                                    "重复的 host:port, 已被第 $lineNumber 行覆盖",
                                )
                        }
                    }
                }
            }
        }
        return V2DecodeResult.Parsed(
            entries = kept.values.map { it.entry }.sortedWith(compareBy({ it.host }, { it.port })),
            issues = issues.sortedBy { it.lineNumber },
        )
    }

    /** 统一换行语义: 按 `\n` 切分并去掉行尾 `\r`, 行号 = 下标 + 1。 */
    private fun linesOf(text: String): List<String> = text.split('\n').map { it.removeSuffix("\r") }

    private fun parseEntryLine(line: String): EntryParse =
        try {
            EntryParse.Valid(parseEntryStrict(line))
        } catch (e: InvalidEntry) {
            EntryParse.Invalid(e.kind, e.reason)
        }

    /** 逐项校验; 任何失败抛 [InvalidEntry] (带人话原因), 由 [parseEntryLine] 折叠成 issue。 */
    private fun parseEntryStrict(line: String): V2Entry {
        val parts = line.trim().split(' ', '\t').filter { it.isNotEmpty() }
        if (parts.size != ENTRY_FIELDS) {
            malformed("字段数 ${parts.size} ≠ $ENTRY_FIELDS (期望 host,port 类型 blob 指纹)")
        }
        val hostPort = parseHostPort(parts[0]) ?: malformed("首字段不是 host,port: ${parts[0]}")
        val blob =
            try {
                Base64.getDecoder().decode(parts[2])
            } catch (_: IllegalArgumentException) {
                malformed("条目 blob 不是合法 base64")
            }
        val entry = parseBlob(blob)
        if (hostPort.first != entry.host || hostPort.second != entry.port) {
            malformed("明文 host:port 与 blob 不一致: ${hostPort.first}:${hostPort.second}")
        }
        if (parts[1] != entry.keyType) malformed("明文类型与 blob 不一致: ${parts[1]} vs ${entry.keyType}")
        if (!parts[3].startsWith(SHA256_PREFIX)) malformed("指纹前缀不是 SHA256:")
        if (parts[3] != entry.fingerprint) {
            reject(V2IssueKind.FINGERPRINT_MISMATCH, "指纹不匹配: 存储 ${parts[3]}, 实算 ${entry.fingerprint}")
        }
        return entry
    }

    /** 明文前缀 `host,port`; 端口取最后一个逗号之后 (host 本身允许冒号/IPv6/逗号)。 */
    private fun parseHostPort(field: String): Pair<String, Int>? {
        val comma = field.lastIndexOf(',')
        if (comma <= 0 || comma == field.lastIndex) return null
        val port = field.substring(comma + 1).toIntOrNull() ?: return null
        if (port !in MIN_PORT..MAX_PORT) return null
        return field.substring(0, comma) to port
    }

    private fun parseBlob(blob: ByteArray): V2Entry =
        try {
            DataInputStream(ByteArrayInputStream(blob)).use { input ->
                val version = input.readUnsignedByte()
                if (version != ENTRY_VERSION) malformed("不支持的条目版本 $version")
                val host = readField(input, MAX_HOST_CHARS, "host")
                val port = input.readUnsignedShort()
                if (port !in MIN_PORT..MAX_PORT) malformed("端口不在 $MIN_PORT..$MAX_PORT: $port")
                val keyType = readField(input, MAX_KEY_TYPE_CHARS, "key 类型")
                val keyLength = input.readInt()
                if (keyLength !in 1..MAX_KEY_BLOB_BYTES || keyLength > input.available()) {
                    malformed("key 长度非法: $keyLength")
                }
                val keyBlob = ByteArray(keyLength)
                input.readFully(keyBlob)
                if (input.read() != -1) malformed("条目 blob 末尾有多余字节")
                V2Entry(host, port, keyType, Base64.getEncoder().encodeToString(keyBlob), fingerprintOf(keyBlob))
            }
        } catch (_: EOFException) {
            malformed("条目 blob 被截断")
        }

    /** u16 长度前缀的 UTF-8 字段; 空 / 超长 / 非法 UTF-8 / 空白 / 控制字符都拒绝。 */
    private fun readField(
        input: DataInputStream,
        maxChars: Int,
        label: String,
    ): String {
        val length = input.readUnsignedShort()
        val bytes = ByteArray(length)
        input.readFully(bytes)
        val value = String(bytes, Charsets.UTF_8)
        if (value.isEmpty()) malformed("$label 为空")
        if (value.length > maxChars) malformed("$label 过长: ${value.length} 字符")
        if (!value.toByteArray(Charsets.UTF_8).contentEquals(bytes)) malformed("$label 不是合法 UTF-8")
        if (value.any { it.isWhitespace() || it.isISOControl() }) malformed("$label 含空白或控制字符")
        return value
    }

    private fun encodeLine(entry: V2Entry): String {
        val blob = Base64.getEncoder().encodeToString(encodeBlob(entry))
        return "${entry.host},${entry.port} ${entry.keyType} $blob ${entry.fingerprint}"
    }

    private fun encodeBlob(entry: V2Entry): ByteArray {
        val keyBlob = Base64.getDecoder().decode(entry.keyBlobBase64)
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeByte(ENTRY_VERSION)
            writeField(out, entry.host)
            out.writeShort(entry.port)
            writeField(out, entry.keyType)
            out.writeInt(keyBlob.size)
            out.write(keyBlob)
        }
        return buffer.toByteArray()
    }

    private fun writeField(
        out: DataOutputStream,
        value: String,
    ) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        out.writeShort(bytes.size)
        out.write(bytes)
    }

    /** 写出前自检: 字段边界、key 可解码、指纹必须等于 key 的实算值 (不让错行落盘)。 */
    private fun validateForEncode(entry: V2Entry) {
        require(entry.host.isNotEmpty() && entry.host.length <= MAX_HOST_CHARS) { "host 长度非法: ${entry.host.length}" }
        require(entry.host.none { it.isWhitespace() || it.isISOControl() }) { "host 含空白或控制字符: ${entry.host}" }
        require(entry.port in MIN_PORT..MAX_PORT) { "端口不在 $MIN_PORT..$MAX_PORT: ${entry.port}" }
        require(entry.keyType.isNotEmpty() && entry.keyType.length <= MAX_KEY_TYPE_CHARS) { "key 类型长度非法" }
        require(entry.keyType.none { it.isWhitespace() || it.isISOControl() }) { "key 类型含空白或控制字符" }
        val keyBlob =
            try {
                Base64.getDecoder().decode(entry.keyBlobBase64)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("key 不是合法 base64: ${entry.keyBlobBase64.take(16)}…")
            }
        require(keyBlob.isNotEmpty() && keyBlob.size <= MAX_KEY_BLOB_BYTES) { "key 长度非法: ${keyBlob.size}" }
        require(entry.fingerprint == fingerprintOf(keyBlob)) { "指纹与 key 不匹配: ${entry.fingerprint}" }
    }

    private fun reject(
        kind: V2IssueKind,
        reason: String,
    ): Nothing = throw InvalidEntry(kind, reason)

    private fun malformed(reason: String): Nothing = reject(V2IssueKind.MALFORMED, reason)
}

/**
 * 一条 known_hosts v2 记录。
 *
 * [keyBlobBase64] 是原始主机公钥 blob 的标准 base64; 值语义只比较它, [keyBlob] 每次调用解码
 * 一份新副本。指纹恒为 OpenSSH 标准公式 ([KnownHostsV2Codec.fingerprintOf])。
 */
internal data class V2Entry(
    val host: String,
    val port: Int,
    val keyType: String,
    val keyBlobBase64: String,
    val fingerprint: String,
) {
    val keyBlob: ByteArray get() = Base64.getDecoder().decode(keyBlobBase64)

    companion object {
        /** 从原始 key blob 构造条目, 指纹现算 (不信任调用方传入的展示值)。 */
        fun of(
            host: String,
            port: Int,
            keyType: String,
            keyBlob: ByteArray,
        ): V2Entry {
            val keyBlobBase64 = Base64.getEncoder().encodeToString(keyBlob)
            return V2Entry(host, port, keyType, keyBlobBase64, KnownHostsV2Codec.fingerprintOf(keyBlob))
        }
    }
}

/** issue 的分类; 迁移层据此决定是"保留原文"还是"人工复核指纹冲突"。 */
internal enum class V2IssueKind {
    /** 行/字段/blob 无法解析 (坏 base64、截断、端口越界、明文与 blob 不一致…)。 */
    MALFORMED,

    /** 同一 host:port 的旧行被后面的行覆盖 (last-wins), 原文保留以便复查。 */
    DUPLICATE,

    /** 行尾指纹与 key blob 的实算值不一致: 可能被篡改或损坏, 必须 fail closed。 */
    FINGERPRINT_MISMATCH,
}

/** 一条没有进入 [V2DecodeResult.Parsed.entries] 的行: 原文 + 行号 + 分类 + 原因, 绝不丢弃。 */
internal data class V2Issue(
    val lineNumber: Int,
    val line: String,
    val kind: V2IssueKind,
    val reason: String,
)

/** [KnownHostsV2Codec.decode] 的结果。 */
internal sealed interface V2DecodeResult {
    /** 没有 v2 版本头: v1 或空文件, 由 legacy reader 负责 ([firstLine] 仅供诊断)。 */
    data class NotV2(
        val firstLine: String?,
    ) : V2DecodeResult

    /** 有版本头: [entries] 按 (host, port) 升序且已去重, [issues] 按行号升序保存全部问题行。 */
    data class Parsed(
        val entries: List<V2Entry>,
        val issues: List<V2Issue>,
    ) : V2DecodeResult {
        val isClean: Boolean get() = issues.isEmpty()

        fun entryFor(
            host: String,
            port: Int,
        ): V2Entry? = entries.firstOrNull { it.host == host && it.port == port }
    }
}

/** 单行解析结果 (内部用)。 */
private sealed interface EntryParse {
    data class Valid(
        val entry: V2Entry,
    ) : EntryParse

    data class Invalid(
        val kind: V2IssueKind,
        val reason: String,
    ) : EntryParse
}

/** 已保留记录 + 它的来源行 (重复时用来报告被覆盖的那一行)。 */
private data class IndexedEntry(
    val entry: V2Entry,
    val lineNumber: Int,
    val line: String,
)

/** 行内解析失败 (携带分类), 只在编解码器内部流转。 */
private class InvalidEntry(
    val kind: V2IssueKind,
    val reason: String,
) : Exception(reason)
