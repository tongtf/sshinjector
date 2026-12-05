package cn.srv0.sshinjector.data.local

import android.content.Context
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.vpn.DomainSuffixSet
import cn.srv0.sshinjector.domain.vpn.GfwListMatcher
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

sealed interface DomainListState {
    data object Idle : DomainListState

    data object Loading : DomainListState

    data class Ready(
        val matcher: GfwListMatcher,
        val source: DomainListSource,
        val updatedAt: Long?,
    ) : DomainListState

    data class Error(
        val message: String,
    ) : DomainListState
}

enum class DomainListSource { BUILTIN, DISK, URL }

/**
 * 域名列表(白名单/黑名单)的拉取、解码、持久化与匹配。
 *
 * 列表来源优先级: 磁盘缓存 > 内置默认列表; 手动/自动更新时从配置的 URL 拉取,
 * 支持 base64(gfwlist) 与纯文本两种格式。
 */
@Singleton
class DomainListManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val settings: SettingsDataStore,
    ) {
        private val _state = MutableStateFlow<DomainListState>(DomainListState.Idle)
        val state: StateFlow<DomainListState> = _state.asStateFlow()

        private val _overlayVersion = MutableStateFlow(0L)

        /** 叠加层版本号: 应用/撤销后自增, 供 UI 徽标即时刷新 (设计 §8.3)。 */
        val overlayVersion: StateFlow<Long> = _overlayVersion.asStateFlow()

        /** 叠加层的两个集合必须一次读出, 否则并发 apply 会让"新 added + 旧 removed"错配。 */
        private data class Overlay(
            val added: Set<String>,
            val removed: Set<String>,
        )

        @Volatile private var overlay: Overlay = Overlay(emptySet(), emptySet())

        /**
         * 始终可用的基础 matcher。刷新期间 state 会短暂变成 Loading/Error, 但匹配绝不能因此
         * 静默退化成"只有叠加层" —— 那会让全部基础规则失效、该走隧道的域名直接直连。
         */
        @Volatile private var activeMatcher: GfwListMatcher = GfwListMatcher.parse(BUILTIN_LIST)

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * 串行化所有"磁盘缓存 → state"的写路径 (启动加载与手动/自动刷新)。
         * 没有它时两次 update 的 content/checksum 写入会交错, 摘要与内容错配 →
         * 下次 [loadFromDisk] 判定缓存失效并删回内置清单。
         */
        private val updateMutex = Mutex()

        init {
            scope.launch {
                updateMutex.withLock {
                    try {
                        loadFromDisk()
                        reloadOverlay()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // 磁盘/DataStore 失败不能让 state 永远停在 Idle; activeMatcher 仍是内置清单
                        _state.value = DomainListState.Error(e.message ?: "域名列表加载失败")
                    }
                }
            }
        }

        val matcher: GfwListMatcher?
            get() = activeMatcher

        /**
         * 名单匹配 = **叠加层优先** + 既有 gfwlist 语义:
         * 强制直连 → false; 强制走隧道 → true; 否则回退基础清单 (含 `@@` 例外)。
         * 叠加层是内存字段, 所以应用后**本次查询立即生效** (DOMAIN_SPLIT 每次查询都读它), 不需要重连。
         */
        fun matches(host: String): Boolean {
            val h = DomainSuffixSet.normalize(host)
            if (h.isEmpty()) return false
            val overlayNow = overlay
            if (DomainSuffixSet.matches(overlayNow.removed, h)) return false
            if (DomainSuffixSet.matches(overlayNow.added, h)) return true
            return activeMatcher.matches(h)
        }

        /** 应用统计叠加层 (入参会被 normalize; 空串元素丢弃)。 */
        fun applyOverlay(
            added: Set<String>,
            removed: Set<String>,
        ) {
            overlay = Overlay(normalizeSet(added), normalizeSet(removed))
            _overlayVersion.value = _overlayVersion.value + 1
        }

        /**
         * 从 DataStore 读回叠加层 (启动 / 应用 / 撤销后调用)。
         *
         * **硬纪律**: [update] 拉取远端清单时**不许** touch 这两个键 —— 用户数据不被远端覆盖。
         */
        suspend fun reloadOverlay() {
            val added = runCatching { settings.domainListAddedFromStats.first() }.getOrElse { emptySet() }
            val removed = runCatching { settings.domainListRemovedFromStats.first() }.getOrElse { emptySet() }
            applyOverlay(added, removed)
        }

        private fun normalizeSet(domains: Set<String>): Set<String> {
            val out = HashSet<String>(domains.size)
            for (d in domains) {
                val n = DomainSuffixSet.normalize(d)
                if (n.isNotEmpty()) out.add(n)
            }
            return out
        }

        /**
         * 从磁盘加载上次持久化的列表, 无缓存则使用内置默认列表。
         *
         * 两次 rename 之间进程被杀会留下"新内容 + 旧摘要 + 待定摘要"的状态,
         * 这里优先用待定摘要恢复, 让刚写完的新缓存可用, 而不是误删回内置清单。
         */
        private suspend fun loadFromDisk() {
            val file = listFile()
            if (file.exists()) {
                val content = runCatching { file.readText() }.getOrNull()
                if (content != null && verifyChecksum(content)) {
                    useList(content, DomainListSource.DISK, settings.getDomainListLastUpdate())
                    cleanupTempFiles()
                    return
                }
                if (content != null && promotePendingChecksum(content)) {
                    useList(content, DomainListSource.DISK, settings.getDomainListLastUpdate())
                    return
                }
            }
            // 缓存缺失/被判无效: 三件一起清掉, 回到内置清单
            file.delete()
            checksumFile().delete()
            checksumTmpFile().delete()
            contentTmpFile().delete()
            // 缓存被判无效后必须让 shouldRefresh() 返回 true, 否则旧时间戳会让内置清单
            // 一直用满 24 小时 (现场表现: 规则配了却始终不生效)。
            settings.setDomainListLastUpdate(0L)
            useList(BUILTIN_LIST, DomainListSource.BUILTIN, null)
        }

        private fun useList(
            text: String,
            source: DomainListSource,
            updatedAt: Long?,
        ) {
            val matcher = GfwListMatcher.parse(text)
            activeMatcher = matcher
            _state.value = DomainListState.Ready(matcher, source, updatedAt)
        }

        /**
         * 从配置的 URL 拉取并应用新列表, 成功时持久化到磁盘。
         */
        suspend fun update(): DomainListState =
            updateMutex.withLock {
                // 取消不是失败: 恢复刷新前状态, 否则设置页会永远停在 Loading
                val previous = _state.value
                _state.value = DomainListState.Loading
                try {
                    withContext(Dispatchers.IO) {
                        // 旧版本可能已经把空串写进 DataStore (fallback 只认"键不存在"),
                        // 空值一律按默认地址处理, 否则每次刷新都 fetch("") 失败。
                        val url =
                            settings.domainListUrl
                                .first()
                                .ifBlank { SettingsDataStore.DEFAULT_DOMAIN_LIST_URL }
                        val raw = fetch(url)
                        val decoded = decodeBase64OrPlain(raw)
                        require(decoded.isNotBlank()) { "列表内容为空" }
                        // 拒绝 HTML 错误页 (网关/中间人常见响应), 防止恶意内容混入
                        require(!decoded.looksLikeHtml()) { "列表内容不是有效文本 (疑似 HTML 错误页)" }
                        val matcher = GfwListMatcher.parse(decoded)
                        require(matcher.ruleCount > 0) { "列表未包含任何有效规则" }
                        persistList(decoded)
                        settings.setDomainListLastUpdate(System.currentTimeMillis())
                        activeMatcher = matcher
                        DomainListState.Ready(matcher, DomainListSource.URL, settings.getDomainListLastUpdate()).also {
                            _state.value = it
                        }
                    }
                } catch (e: CancellationException) {
                    // 取消不是"列表更新失败": 恢复刷新前状态, 再原样上抛。
                    _state.value = previous
                    throw e
                } catch (e: Exception) {
                    DomainListState.Error(e.message ?: "列表更新失败").also { _state.value = it }
                    // 保留上一次可用的 activeMatcher: matches() 绝不因一次刷新失败而全部放行
                }
            }

        /**
         * 距上次更新超过 24 小时时提示需要刷新。
         */
        suspend fun shouldRefresh(): Boolean {
            val last = settings.getDomainListLastUpdate()
            if (last == null) return true
            return System.currentTimeMillis() - last > UPDATE_INTERVAL_MILLIS
        }

        private fun fetch(url: String): String = fetchListText(url)

        /**
         * gfwlist 原始内容是 base64, 若文本全部由 base64 字符组成则解码, 否则按纯文本处理。
         */
        private fun decodeBase64OrPlain(text: String): String {
            val compact = text.filterNot { it.isWhitespace() }
            val isBase64ish =
                compact.isNotEmpty() &&
                    compact.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }
            if (!isBase64ish) return text
            return try {
                Base64.getMimeDecoder().decode(text).toString(Charsets.UTF_8)
            } catch (e: IllegalArgumentException) {
                text
            }
        }

        private fun listFile(): File = File(context.filesDir, LIST_FILE_NAME)

        private fun checksumFile(): File = File(context.filesDir, LIST_FILE_NAME + ".sha256")

        private fun contentTmpFile(): File = File(context.filesDir, LIST_FILE_NAME + ".tmp")

        private fun checksumTmpFile(): File = File(context.filesDir, LIST_FILE_NAME + ".sha256.tmp")

        /**
         * 持久化列表内容 + SHA-256 摘要, 用于加载时检测磁盘文件被篡改/损坏。
         *
         * 内容与摘要是两个文件, 无法整体原子替换。这里各自先写临时文件再 rename,
         * 并且**先换内容、后换摘要**:
         * - 崩溃在两次 rename 之间 → 磁盘是"新内容 + 旧摘要", 而 `.sha256.tmp` 里已是
         *   新摘要; [loadFromDisk] 的 [promotePendingChecksum] 会把它提升为正式摘要。
         * - 崩溃在第一次 rename 之前 → 旧内容 + 旧摘要仍然自洽, 旧缓存继续可用。
         * 因此任一时刻都不会把"上一次已验证的缓存"毁成不可用 (最坏也只是下次加载时恢复)。
         */
        private fun persistList(content: String) {
            val contentTmp = contentTmpFile()
            val checksumTmp = checksumTmpFile()
            contentTmp.writeText(content)
            checksumTmp.writeText(sha256Hex(content))
            replaceAtomically(contentTmp, listFile())
            replaceAtomically(checksumTmp, checksumFile())
        }

        private fun replaceAtomically(
            source: File,
            target: File,
        ) {
            val sourcePath = source.toPath()
            val targetPath = target.toPath()
            try {
                Files.move(
                    sourcePath,
                    targetPath,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                // 少数文件系统不支持 ATOMIC_MOVE: 退回普通 replace (仍比直接覆盖更接近原子)
                Files.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        /**
         * 恢复"内容已换、摘要未换"的中间态: 若待定摘要与当前落盘内容配对, 把它提升为正式摘要。
         * 配对不上说明是更早一次被中断更新留下的残留, 直接丢弃。
         */
        private fun promotePendingChecksum(content: String): Boolean {
            val pending = checksumTmpFile()
            if (!pending.exists()) return false
            val expected = runCatching { pending.readText().trim() }.getOrNull()
            if (expected.isNullOrEmpty() || expected != sha256Hex(content)) {
                runCatching { pending.delete() }
                return false
            }
            return runCatching {
                replaceAtomically(pending, checksumFile())
                true
            }.getOrDefault(false)
        }

        private fun cleanupTempFiles() {
            runCatching { checksumTmpFile().delete() }
            runCatching { contentTmpFile().delete() }
        }

        /**
         * 校验磁盘缓存与持久化时的摘要一致。摘要缺失 (旧版缓存) 时视为通过, 兼容升级。
         */
        private fun verifyChecksum(content: String): Boolean {
            val expected = runCatching { checksumFile().readText().trim() }.getOrNull()
            if (expected.isNullOrEmpty()) return true
            return sha256Hex(content) == expected
        }

        private fun sha256Hex(content: String): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            return digest.digest(content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        /**
         * 判断文本是否像 HTML (网关/中间人错误页特征), 用于拒绝下载内容。
         */
        private fun String.looksLikeHtml(): Boolean {
            val head = trimStart().take(256)
            if (head.startsWith("<!DOCTYPE", ignoreCase = true) || head.startsWith("<html", ignoreCase = true)) {
                return true
            }
            return head.contains("<title", ignoreCase = true) && head.contains("</title>", ignoreCase = true)
        }

        private companion object {
            const val LIST_FILE_NAME = "domain_list.txt"
            const val UPDATE_INTERVAL_MILLIS = 24L * 60 * 60 * 1000

            val BUILTIN_LIST =
                """
                google.com
                www.google.com
                youtube.com
                facebook.com
                twitter.com
                x.com
                instagram.com
                wikipedia.org
                github.com
                telegram.org
                t.me
                wa.me
                vk.com
                """.trimIndent()
        }
    }
