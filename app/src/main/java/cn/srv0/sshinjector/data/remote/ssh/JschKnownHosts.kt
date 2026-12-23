package cn.srv0.sshinjector.data.remote.ssh

import android.content.Context
import android.util.Log
import com.jcraft.jsch.HostKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** 指纹 token 前缀 (SHA-256, OpenSSH 展示格式)。 */
private const val FINGERPRINT_PREFIX = "SHA256:"

/** 应用私有 known_hosts 行的最少字段数: `host,port keytype base64key fingerprint`。 */
internal const val KNOWN_HOSTS_MIN_FIELDS = 4

/**
 * 行是否归属 (host, port): 取**解析后的首字段** (`trim().split(' ', '\t')`, 与 [KnownHostsV2Codec]
 * 的解析口径一致), 而不是字面前缀 `"host,port "`。
 *
 * issue 行是原样保留的, 可能带前导空白或用制表符分隔: 前缀匹配会把它们当成"别的 host 的垃圾行"
 * → [StoredFingerprint.Absent] → `check()` 把损坏的固定值当首连, 用户确认后就被覆盖。
 * 写入/删除也必须用同一口径, 否则该 host 的坏行永远清不掉 (「重置主机指纹」无效)。
 */
private fun lineBelongsTo(
    line: String,
    host: String,
    port: Int,
): Boolean = line.trim().split(' ', '\t').firstOrNull() == "$host,$port"

/**
 * 原子写的唯一核心 (文本 / 字节 / 加密载荷共用): 同目录临时文件 → [write] 写入 + flush + fsync
 * → [move] 覆盖目标。rename 之后目标要么是完整旧内容、要么是完整新内容, 崩溃/断电/磁盘满
 * 都不会留下空文件或半行 (旧 truncate+rewrite 会, 下次连接就把主机当陌生主机静默重 TOFU, TM-02)。
 * 任何失败都删掉临时文件。fsync 只保证文件内容; 目录项持久化不在 Java 能力范围内。
 *
 * @param write 把完整内容写进临时文件流。
 */
internal fun atomicWrite(
    target: File,
    write: (OutputStream) -> Unit,
    move: (source: Path, target: Path, atomic: Boolean) -> Unit = ::moveFile,
) {
    val tmp = File.createTempFile("${target.name}.", ".tmp", target.absoluteFile.parentFile)
    try {
        FileOutputStream(tmp).use { out ->
            write(out)
            out.flush()
            out.fd.sync()
        }
        val source = tmp.toPath()
        val destination = target.toPath()
        try {
            move(source, destination, true)
        } catch (_: AtomicMoveNotSupportedException) {
            // 少数文件系统不支持 ATOMIC_MOVE: 退回普通 replace, 仍比直接截断目标安全
            Log.w("KnownHosts", "atomic move unsupported for ${target.name}, falling back to REPLACE_EXISTING")
            move(source, destination, false)
        }
    } catch (e: Exception) {
        tmp.delete()
        throw e
    }
}

/** 原子写 UTF-8 文本 (known_hosts / 类型旁路表 / 明文 meta)。 */
internal fun atomicWriteText(
    target: File,
    content: String,
    move: (source: Path, target: Path, atomic: Boolean) -> Unit = ::moveFile,
) {
    atomicWrite(target, { out -> out.write(content.toByteArray(Charsets.UTF_8)) }, move)
}

/** 原子写字节 (私钥 / 加密 meta 这类不可解码的二进制载荷, 字节内容由调用方保证)。 */
internal fun atomicWriteBytes(
    target: File,
    bytes: ByteArray,
    move: (source: Path, target: Path, atomic: Boolean) -> Unit = ::moveFile,
) {
    atomicWrite(target, { out -> out.write(bytes) }, move)
}

private fun moveFile(
    source: Path,
    target: Path,
    atomic: Boolean,
) {
    if (atomic) {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } else {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * 计算 SSH 主机密钥的 SHA-256 指纹 (OpenSSH 标准): "SHA256:<base64>"。
 * 对**原始 key blob 字节**做 SHA-256, digest 再 base64 (**无填充**) — 与 `ssh-keygen -lf` 一致,
 * UI 指纹可与服务器侧带外对账。旧版对 base64(blob) 的 ASCII 做摘要, 存量记录由
 * [legacyFingerprintOfBlob] 兼容比对, 新写入一律用本公式。JVM 单测可直接断言。
 */
internal fun computeFingerprint(hostKey: HostKey): String = fingerprintOfBlob(keyBlobOf(hostKey))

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
internal fun fingerprintMatches(
    configured: String,
    blob: ByteArray,
): Boolean = configured == fingerprintOfBlob(blob) || configured == legacyFingerprintOfBlob(blob)

/**
 * known_hosts 中 (host, port) 的存储状态 (见 [KnownHostsManager.getStoredFingerprintState])。
 * 存在的意义是把「没有记录」(首连, 允许 TOFU) 与「有记录但指纹字段损坏」
 * (必须 fail closed, 绝不能当陌生主机重新信任) 分开。
 */
internal sealed interface StoredFingerprint {
    /** 没有任何匹配行: 正常的首次连接。 */
    data object Absent : StoredFingerprint

    /** 行带合法指纹 (OpenSSH 标准无填充, 或旧版带填充)。 */
    data class Present(
        val fingerprint: String,
    ) : StoredFingerprint

    /** 行存在但没有可解析的指纹: 记录损坏, 只能由用户显式重置。 */
    data class Malformed(
        val reason: String,
    ) : StoredFingerprint
}

/** 单行指纹字段的解析结果。 */
private sealed interface FingerprintToken {
    data class Valid(
        val token: String,
    ) : FingerprintToken

    data class Invalid(
        val reason: String,
    ) : FingerprintToken
}

/**
 * 解析行尾指纹 token: 只接受 `SHA256:<base64>`。
 *
 * OpenSSH 标准 (无填充) 与旧版非标 (带填充) 的载荷都能被 [Base64.getDecoder] 解出,
 * 所以合法/存量格式不受影响; 该值会展示在服务器编辑页, 畸形行必须 fail closed
 * —— 不能让任意尾字段 (如 `!!!not-base64`、`MD5:…`) 冒充指纹。
 */
private fun parseFingerprintToken(line: String): FingerprintToken {
    // 格式: host,port keytype base64key SHA256:fingerprint
    val parts = line.split(" ")
    if (parts.size < KNOWN_HOSTS_MIN_FIELDS) return FingerprintToken.Invalid("记录字段不足")
    val token = parts.last()
    if (!token.startsWith(FINGERPRINT_PREFIX)) return FingerprintToken.Invalid("指纹前缀不是 SHA256:")
    val payload = token.substring(FINGERPRINT_PREFIX.length)
    if (payload.isEmpty()) return FingerprintToken.Invalid("指纹载荷为空")
    return try {
        Base64.getDecoder().decode(payload)
        FingerprintToken.Valid(token)
    } catch (_: IllegalArgumentException) {
        FingerprintToken.Invalid("指纹载荷不是合法 base64")
    }
}

/**
 * 重写 v2 文件时可安全交回 [KnownHostsV2Codec.encode] 的问题行: 只排除 [V2IssueKind.DUPLICATE]
 * (被后行覆盖的旧记录, 重发会让旧 key 在胜出行被删/改后“复活”)。其余 issue 行 encode 都原样
 * 接受 (含与版本头相同的行、内嵌 `\r`/NUL 的行, 见其 KDoc) —— 它们是“迁移不静默丢行”的唯一证据。
 */
@Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
internal fun encodablePreserved(issues: List<V2Issue>): List<String> =
    issues.filter { it.kind != V2IssueKind.DUPLICATE }.map { it.line }

/**
 * SSH 主机密钥管理工具。
 *
 * **落盘格式是应用私有的, 不是 OpenSSH known_hosts**: v1 每行
 * `host,port keytype base64(key) fingerprint`; host 用 `,port` 而非 `[host]:port`,
 * 不支持 hashed host/通配/`@cert-authority`/`@revoked`; v1 key 字段是对 JSch base64 的
 * 二次编码; 指纹 `SHA256:<base64>` (无填充 = 标准公式, 带填充 = 旧版兼容)。
 * 只能由本应用读写, 不能与 OpenSSH known_hosts 互换。
 *
 * **v2 格式** ([KnownHostsV2Codec], 首行 `# sshinjector known_hosts v2`): 遇到非空 v1
 * 文件会在后台单线程上一次性迁移 (备份 `known_hosts.bak-v1` → 可解析行转 v2, 坏行原样保留 →
 * 原子替换), 读路径不等待迁移、期间继续按 v1 服务; 失败则保留 v1 继续按 v1 读、下次重试。
 * 回滚旧版本时恢复备份即可。
 * 类型旁路表 `known_hosts_types` 同样是私有格式 (`host,port keytype`)。
 *
 * **迁移 scope 由外部持有**: 生产注入 [KnownHostsMigrationScope] 的进程级单例 (绑定单线程迁移车道,
 * 随进程存活、**刻意不取消**); 本类不再为每个实例新建 `CoroutineScope`, 多实例也不会累积 scope。
 * 测试可自行传入 `TestScope` / 测试调度器上的 scope 保持确定性。
 */
@Singleton
class KnownHostsManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        @KnownHostsMigrationScope scope: CoroutineScope,
    ) {
        /** 测试/兼容入口: 迁移同步执行 (与迁移前行为一致); 生产一律走注入的进程级 scope。 */
        internal constructor(context: Context) : this(context, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))

        /**
         * 测试入口: 调用方给调度器, 本实例包一个仅测试用的 scope (虚拟时间靠它推进)。
         * 生产不走这里 —— 生产注入 [KnownHostsMigrationScope] 的进程级单例, 不会每实例新建。
         */
        internal constructor(context: Context, migrationDispatcher: CoroutineDispatcher) :
            this(context, CoroutineScope(SupervisorJob() + migrationDispatcher))

        private val knownHostsFile = File(context.filesDir, "known_hosts")

        /**
         * 主机密钥**类型**的旁路记录。known_hosts 被删/损坏时仍要给 `hostKeyAlgorithms()` 提供
         * 已固定类型, 否则「DB 有指纹但类型未知」会按旧版 p256 优先 → 升级后新 TOFU 的
         * ed25519 服务器会协商出 p256 而 CHANGED (OCR 2026-12-09 复核发现)。
         * 只存类型, 不存密钥/指纹, 不参与任何认证判断。
         */
        private val knownHostsTypesFile = File(context.filesDir, "known_hosts_types")

        /** 迁移前的 v1 原文备份; 回滚旧版本时复制回 `known_hosts` 即可 (旧读取器只认 v1)。 */
        private val knownHostsBackupFile = File(context.filesDir, "known_hosts.bak-v1")
        private val lock = Any()
        private val migrator =
            KnownHostsMigrator(knownHostsFile, knownHostsTypesFile, knownHostsBackupFile, lock, scope)

        /** 迁移 scope (测试用): 生产恒为 Hilt 注入的进程级单例, 不是本实例新建的。 */
        internal val migrationScope: CoroutineScope
            get() = migrator.scope

        /** 测试钩子 (生产恒为 null): 迁移解析完成、取锁提交之前的插入点。 */
        internal var beforeMigrationCommit: (() -> Unit)?
            get() = migrator.beforeCommit
            set(value) {
                migrator.beforeCommit = value
            }

        init {
            if (!knownHostsFile.exists()) {
                knownHostsFile.createNewFile()
            }
            // 非阻塞: 迁移投递到后台单线程; 读路径在迁移完成前继续按 v1 服务
            migrator.request()
        }

        /** known_hosts 文件路径（HostKeyRepository.getKnownHostsRepositoryID 用）。 */
        val repositoryId: String
            get() = knownHostsFile.absolutePath

        /**
         * 保存主机密钥到 known_hosts 文件 (同 host:port 的旧行被替换)。
         */
        fun saveHostKey(
            host: String,
            port: Int,
            hostKey: HostKey,
        ) {
            val fingerprint = synchronized(lock) { writeHostKeyLocked(host, port, hostKey) }
            Log.d("KnownHosts", "Saved host key for $host:$port ($fingerprint)")
        }

        /**
         * 只在 (host, port) **没有任何记录**时写入, 返回写入的指纹 (未写入 = null)。
         *
         * 显式信任确认后, 同一 host:port 的多条并行 KEX 会同时被放行 (协调器把它们合并成一组):
         * 「检查 + 写入」必须在同一把文件锁内, 否则后到者覆盖先到者或重复触发 onFirstTrust。
         * 已有记录 (含损坏行) 一律不碰: 损坏行只能由用户在服务器编辑页显式重置。
         */
        fun saveIfAbsent(
            host: String,
            port: Int,
            hostKey: HostKey,
        ): String? =
            synchronized(lock) {
                if (readRecord(host, port) != StoredFingerprint.Absent) return@synchronized null
                writeHostKeyLocked(host, port, hostKey)
            }

        /** 持 [lock] 调用: 替换该 host:port 的行并同步类型旁路表, 返回写入的指纹。 */
        private fun writeHostKeyLocked(
            host: String,
            port: Int,
            hostKey: HostKey,
        ): String {
            val fingerprint = computeFingerprint(hostKey)
            val keyType = hostKey.getType()
            migrator.request()
            val text = knownHostsFile.readText()
            val prefix = "$host,$port "
            val content =
                if (KnownHostsV2Codec.isV2(text)) {
                    val parsed = KnownHostsV2Codec.decode(text) as V2DecodeResult.Parsed
                    val entries =
                        parsed.entries.filterNot { it.host == host && it.port == port } +
                            V2Entry.of(host, port, keyType, keyBlobOf(hostKey))
                    // 显式重写 = 清掉该 host:port 的坏行 (与 v1 的前缀过滤同义), 其余原样保留
                    val preserved =
                        parsed.issues.filterNot { lineBelongsTo(it.line, host, port) }.let(::encodablePreserved)
                    KnownHostsV2Codec.encode(entries, preserved)
                } else {
                    // v1 写路径保持原样 (双重 base64 key); 迁移只发生在读取时
                    val keyBlob = Base64.getEncoder().encodeToString(hostKey.getKey().toByteArray())
                    val line = "$host,$port $keyType $keyBlob $fingerprint\n"
                    val lines = text.lines().filter { !it.startsWith(prefix) }
                    buildString {
                        lines.forEach { append(it).append('\n') }
                        append(line)
                    }
                }
            atomicWriteText(knownHostsFile, content)
            writeHostTypeLocked(host, port, keyType)
            return fingerprint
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
                migrator.request()
                val text = knownHostsFile.readText()
                if (KnownHostsV2Codec.isV2(text)) {
                    val parsed = KnownHostsV2Codec.decode(text) as? V2DecodeResult.Parsed ?: return false
                    val entries = parsed.entries.filterNot { it.host == host && it.port == port }
                    val issues = parsed.issues.filterNot { lineBelongsTo(it.line, host, port) }
                    if (entries.size == parsed.entries.size && issues.size == parsed.issues.size) return false
                    atomicWriteText(knownHostsFile, KnownHostsV2Codec.encode(entries, encodablePreserved(issues)))
                } else {
                    val lines = text.lines()
                    val kept = lines.filter { !it.startsWith(prefix) }
                    if (kept.size == lines.size) return false
                    atomicWriteText(knownHostsFile, kept.joinToString("") { "$it\n" })
                }
                removeHostTypeLocked(host, port)
            }
            Log.d("KnownHosts", "Removed host key for $host:$port")
            return true
        }

        /**
         * (host, port) 的记录状态 (v2 感知, [getStoredFingerprintState] 的同义入口): v2 条目 → Present;
         * 首字段是该 host:port 的 issue 行 (坏 blob / 指纹不匹配…) → Malformed (必须 CHANGED, 绝不 TOFU),
         * 其它不可归属的垃圾行不影响本 host (Absent); v1 文件 → 旧的行前缀 + 尾指纹解析 (迁移失败时)。
         * 文件不存在 = Absent; 文件存在但读不出来原样抛出 (fail closed)。
         */
        internal fun readRecord(
            host: String,
            port: Int,
        ): StoredFingerprint =
            synchronized(lock) {
                migrator.request()
                if (!knownHostsFile.exists()) return@synchronized StoredFingerprint.Absent
                val text = knownHostsFile.readText()
                when (val parsed = KnownHostsV2Codec.decode(text)) {
                    is V2DecodeResult.Parsed -> readV2Record(parsed, host, port)
                    is V2DecodeResult.NotV2 -> readV1Record(text, host, port)
                }
            }

        private fun readV2Record(
            parsed: V2DecodeResult.Parsed,
            host: String,
            port: Int,
        ): StoredFingerprint {
            parsed.entryFor(host, port)?.let { return StoredFingerprint.Present(it.fingerprint) }
            val issue = parsed.issues.firstOrNull { lineBelongsTo(it.line, host, port) }
            return issue?.let { StoredFingerprint.Malformed("${it.kind}: ${it.reason}") } ?: StoredFingerprint.Absent
        }

        private fun readV1Record(
            text: String,
            host: String,
            port: Int,
        ): StoredFingerprint {
            val line = text.lines().firstOrNull { it.startsWith("$host,$port ") } ?: return StoredFingerprint.Absent
            return when (val token = parseFingerprintToken(line)) {
                is FingerprintToken.Valid -> StoredFingerprint.Present(token.token)
                is FingerprintToken.Invalid -> StoredFingerprint.Malformed(token.reason)
            }
        }

        /** 同 [readRecord]: 区分「没有记录」(首连可 TOFU) 与「记录存在但指纹损坏」(必须 fail closed)。 */
        internal fun getStoredFingerprintState(
            host: String,
            port: Int,
        ): StoredFingerprint = readRecord(host, port)

        /**
         * 读取已存主机密钥，供 HostKeyRepository.getHostKey 的 @revoked 检查；行损坏返回 null。
         * v2 行的 key 字段是单次 base64(原始 blob); v1 行是对 JSch base64 的二次编码, 解两次还原。
         */
        fun getStoredHostKey(
            host: String,
            port: Int,
        ): HostKey? {
            val blob =
                synchronized(lock) {
                    migrator.request()
                    if (!knownHostsFile.exists()) return null
                    val text = knownHostsFile.readText()
                    if (KnownHostsV2Codec.isV2(text)) {
                        (KnownHostsV2Codec.decode(text) as? V2DecodeResult.Parsed)
                            ?.entryFor(host, port)
                            ?.keyBlob
                    } else {
                        val parts = text.lines().firstOrNull { it.startsWith("$host,$port ") }?.split(" ")
                        if (parts == null || parts.size < 3) {
                            null
                        } else {
                            try {
                                Base64.getDecoder().decode(Base64.getDecoder().decode(parts[2]))
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                } ?: return null
            return try {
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
                atomicWriteText(
                    knownHostsTypesFile,
                    (kept + "$prefix$keyType").joinToString("\n", postfix = "\n"),
                )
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
                atomicWriteText(
                    knownHostsTypesFile,
                    kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"),
                )
            } catch (e: Exception) {
                Log.w("KnownHosts", "remove host key type failed for $host:$port: ${e.message}")
            }
        }
    }
