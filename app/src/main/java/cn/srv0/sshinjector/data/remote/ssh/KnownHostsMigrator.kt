package cn.srv0.sshinjector.data.remote.ssh

import android.util.Log
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Qualifier
import javax.inject.Singleton

private const val MAX_PORT = 65535

/**
 * v1 → v2 迁移专用的单线程调度器。
 *
 * 迁移 = 读整个 known_hosts + 逐行解析 + 三次落盘 (备份 / 类型旁路表 / v2 文件), 全是同步 IO,
 * 绝不能跑在主线程 ([KnownHostsManager] 由 Hilt 在主线程构造, init 即请求迁移) 或数据面线程上。
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class KnownHostsMigrationDispatcher

/** 迁移任务执行 scope 的限定符; 生产绑定 = [KnownHostsMigrationModule.provideMigrationScope] 的进程级单例。 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class KnownHostsMigrationScope

/**
 * [KnownHostsMigrationDispatcher] 的绑定: 单例 = 全进程只有一条迁移车道, 天然串行。
 *
 * [provideMigrationScope] 给出这条车道上的**进程级** scope: 整个进程共享一个, 随进程存活,
 * **刻意不取消** (没有 close 入口)。迁移任务极短且幂等, 每次访问重新投递即可; 让每个
 * [KnownHostsManager] 各建一个 `CoroutineScope(SupervisorJob() + dispatcher)` 才是真正的泄漏
 * (实例越多, 永不回收的 scope/Job 越多)。测试可以自己传 `TestScope`/测试调度器上的 scope。
 */
@Module
@InstallIn(SingletonComponent::class)
internal object KnownHostsMigrationModule {
    @Provides
    @Singleton
    @KnownHostsMigrationDispatcher
    fun provideMigrationDispatcher(): CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    @Provides
    @Singleton
    @KnownHostsMigrationScope
    fun provideMigrationScope(
        @KnownHostsMigrationDispatcher dispatcher: CoroutineDispatcher,
    ): CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
}

/**
 * v1 → v2 known_hosts 迁移的非阻塞执行器。
 *
 * ## 线程模型
 *
 * - 所有迁移都在注入的单线程调度器上执行; [request] 只投递任务, 永不做 IO。
 * - [scheduled] 合并并发请求: 同一时刻至多一个任务 (排队或运行中), 其余请求直接返回。
 *   复位挂在任务完成 (`invokeOnCompletion`) 上而不是协程体里: 被取消的 scope / 被拒绝的派发
 *   根本不会执行协程体, 只在体内复位会让标志永久为 true, 本次进程内迁移再也不投递。
 *   任务异常在协程内捕获并记 WARNING (不交给 uncaught handler), 下一次访问自动重试。
 *
 * ## 正确性协议 (与 [KnownHostsManager] 共用同一把 `lock`)
 *
 * 1. 读取与解析在锁外完成, 大文件不会挡住读路径;
 * 2. 提交前在锁内**重新读取并比对原文**: 迁移期间有过写 (内容变了) 就放弃本轮,
 *    由下一次访问重试, 并发写绝不会被旧快照覆盖;
 * 3. 备份、类型旁路表、v2 替换都在锁内完成, 且 v2 替换是原子的 ([atomicWriteText]),
 *    所以读路径读到的永远是完整 v1 或完整 v2。
 *
 * 失败保留 v1 原文件并打 WARNING; 已有 v2 头时直接返回 (幂等)。
 */
internal class KnownHostsMigrator(
    private val knownHostsFile: File,
    private val knownHostsTypesFile: File,
    private val knownHostsBackupFile: File,
    private val lock: Any,
    /**
     * 迁移任务的执行 scope。生产 = Hilt 提供的进程级单例 ([KnownHostsMigrationScope], 绑定单线程车道);
     * 测试 = 调用方给定的 `TestScope` / 测试调度器上的 scope。本类**不创建** scope。
     */
    internal val scope: CoroutineScope,
) {
    private val scheduled = AtomicBoolean(false)

    /** 测试钩子 (生产恒为 null): 解析完成、取锁提交之前执行, 用来确定性地插入并发写。 */
    internal var beforeCommit: (() -> Unit)? = null

    /** 非阻塞请求一次迁移; 已有任务在排队/运行时合并进它。 */
    fun request() {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            scope
                .launch {
                    try {
                        migrate()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 异常绝不能逃出协程: SupervisorJob 下它交给平台的 uncaught handler (Android 上直接崩溃)。
                        // 保留 v1 原文件继续按 v1 读取, invokeOnCompletion 复位后下次访问会重试。
                        Log.w("KnownHosts", "known_hosts v2 迁移任务异常, 保留 v1 原文件并继续按 v1 读取: ${e.message}")
                    }
                }.invokeOnCompletion { scheduled.set(false) }
        } catch (e: Throwable) {
            // kotlinx 1.10.1: 派发被拒时协程先以该异常完成, 再把异常同步重抛到 launch 调用点。
            // 此时拿不到 Job 来挂 invokeOnCompletion, 不在这里复位就会永久卡住后续迁移。
            scheduled.set(false)
            throw e
        }
    }

    private fun migrate() {
        val text = readTextOrNull() ?: return
        if (text.isBlank() || KnownHostsV2Codec.isV2(text)) return
        val migration = migrateV1Text(text)
        // 没有任何可解析记录时不迁移: 没有可转写的内容, 保留 v1 让旧读取器行为逐字节不变
        if (migration.entries.isEmpty()) return
        val preserved = encodablePreserved(migration.issues)
        val encoded = KnownHostsV2Codec.encode(migration.entries, preserved)
        beforeCommit?.invoke()
        synchronized(lock) { commit(text, migration, preserved, encoded) }
    }

    /** 持 [lock]: 原文未被并发写改变才备份并替换; 改变 = 本轮作废, 下次访问重试。 */
    private fun commit(
        text: String,
        migration: V1Migration,
        preserved: List<String>,
        encoded: String,
    ) {
        val currentBytes =
            try {
                knownHostsFile.readBytes()
            } catch (e: Exception) {
                Log.d("KnownHosts", "迁移提交时读取 known_hosts 失败, 跳过本轮: ${e.message}")
                return
            }
        if (String(currentBytes, Charsets.UTF_8) != text) {
            Log.d("KnownHosts", "迁移期间 known_hosts 被改写, 放弃本轮 (下次访问重试)")
            return
        }
        try {
            atomicWriteBytes(knownHostsBackupFile, currentBytes)
            mergeHostTypes(migration.entries)
            atomicWriteText(knownHostsFile, encoded)
            val duplicates = migration.issues.count { it.kind == V2IssueKind.DUPLICATE }
            Log.i(
                "KnownHosts",
                "known_hosts 已迁移到 v2: ${migration.entries.size} 条记录, 保留 ${preserved.size} 行, " +
                    "丢弃 $duplicates 条重复行, 备份 ${knownHostsBackupFile.name}",
            )
        } catch (e: Exception) {
            Log.w("KnownHosts", "known_hosts v2 迁移失败, 保留 v1 原文件并继续按 v1 读取: ${e.message}")
        }
    }

    private fun readTextOrNull(): String? =
        try {
            if (!knownHostsFile.exists()) null else knownHostsFile.readText()
        } catch (_: Exception) {
            // 读不出来就不迁移; 真正的 fail-closed 由调用方读取时抛出的异常保证
            null
        }

    /** 持 [lock]: 为迁移出的条目补齐类型; 只增改不删 (旁路表可能还护着 known_hosts 已删的主机)。best-effort。 */
    private fun mergeHostTypes(entries: List<V2Entry>) {
        if (entries.isEmpty()) return
        try {
            val merged = LinkedHashMap<String, String>()
            if (knownHostsTypesFile.exists()) {
                knownHostsTypesFile.readLines().forEach { line ->
                    val space = line.indexOf(' ')
                    if (space > 0) merged[line.substring(0, space)] = line.substring(space + 1).trim()
                }
            }
            entries.forEach { merged["${it.host},${it.port}"] = it.keyType }
            atomicWriteText(
                knownHostsTypesFile,
                merged.entries.joinToString("\n", postfix = "\n") { "${it.key} ${it.value}" },
            )
        } catch (e: Exception) {
            Log.w("KnownHosts", "迁移时补齐主机密钥类型失败: ${e.message}")
        }
    }
}

private class V1LineError(
    val kind: V2IssueKind,
    message: String,
) : Exception(message)

private data class IndexedV1Entry(
    val entry: V2Entry,
    val lineNumber: Int,
    val line: String,
)

private data class V1Migration(
    val entries: List<V2Entry>,
    val issues: List<V2Issue>,
)

/**
 * 把 v1 文本逐行解析成 v2 条目: 可解析行转 [V2Entry] (指纹按 OpenSSH 标准公式重算;
 * 旧版非标公式只要与 key blob 匹配就被接受并升级), 不可解析行进 issues 原样保留
 * (迁移后仍是 issue → check() 继续 CHANGED, 绝不降级成陌生主机)。同一 host:port
 * 多次出现 = last-wins (与 [KnownHostsV2Codec.decode] 一致), 被覆盖行报 DUPLICATE。
 */
private fun migrateV1Text(text: String): V1Migration {
    val kept = LinkedHashMap<Pair<String, Int>, IndexedV1Entry>()
    val issues = mutableListOf<V2Issue>()
    text.split('\n').forEachIndexed { index, raw ->
        val line = raw.removeSuffix("\r")
        if (line.isBlank()) return@forEachIndexed
        val lineNumber = index + 1
        try {
            val entry = parseV1Line(line)
            val previous = kept.put(entry.host to entry.port, IndexedV1Entry(entry, lineNumber, line))
            if (previous != null) {
                val reason = "重复的 host:port, 已被第 $lineNumber 行覆盖"
                issues += V2Issue(previous.lineNumber, previous.line, V2IssueKind.DUPLICATE, reason)
            }
        } catch (e: V1LineError) {
            issues += V2Issue(lineNumber, line, e.kind, e.message ?: "无法解析")
        }
    }
    return V1Migration(
        entries = kept.values.map { it.entry }.sortedWith(compareBy({ it.host }, { it.port })),
        issues = issues.sortedBy { it.lineNumber },
    )
}

/** 解析一条 v1 行: `host,port type base64(base64(blob)) fingerprint`。 */
private fun parseV1Line(line: String): V2Entry {
    val parts = line.trim().split(' ', '\t').filter { it.isNotEmpty() }
    if (parts.size != KNOWN_HOSTS_MIN_FIELDS) {
        v1Invalid(V2IssueKind.MALFORMED, "字段数 ${parts.size} ≠ $KNOWN_HOSTS_MIN_FIELDS")
    }
    val comma = parts[0].lastIndexOf(',')
    val host = if (comma > 0) parts[0].substring(0, comma) else ""
    val port = if (comma > 0) parts[0].substring(comma + 1).toIntOrNull() else null
    val badHost = host.isEmpty() || host.length > 255 || host.any { it.isWhitespace() || it.isISOControl() }
    if (port == null || port !in 1..MAX_PORT || badHost) {
        v1Invalid(V2IssueKind.MALFORMED, "首字段不是 host,port: ${parts[0]}")
    }
    if (parts[1].length > 64 || parts[1].any { it.isWhitespace() || it.isISOControl() }) {
        v1Invalid(V2IssueKind.MALFORMED, "key 类型非法: ${parts[1]}")
    }
    val blob =
        try {
            Base64.getDecoder().decode(Base64.getDecoder().decode(parts[2]))
        } catch (_: IllegalArgumentException) {
            v1Invalid(V2IssueKind.MALFORMED, "key 字段不是双重 base64")
        }
    if (blob.isEmpty() || blob.size > 64 * 1024) v1Invalid(V2IssueKind.MALFORMED, "key 长度非法: ${blob.size}")
    if (!fingerprintMatches(parts[3], blob)) {
        v1Invalid(V2IssueKind.FINGERPRINT_MISMATCH, "指纹与 key 不匹配")
    }
    return V2Entry.of(host, port, parts[1], blob)
}

/** 迁移解析失败的统一出口 (把 throw 收在一处, 避免每个校验点都是一条 throw 表达式)。 */
private fun v1Invalid(
    kind: V2IssueKind,
    reason: String,
): Nothing = throw V1LineError(kind, reason)
