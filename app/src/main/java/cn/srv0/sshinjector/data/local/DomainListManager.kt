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
import kotlinx.coroutines.withContext
import java.io.File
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

        init {
            scope.launch {
                try {
                    loadFromDisk()
                    reloadOverlay()
                } catch (e: Exception) {
                    // 磁盘/DataStore 失败不能让 state 永远停在 Idle; activeMatcher 仍是内置清单
                    _state.value = DomainListState.Error(e.message ?: "域名列表加载失败")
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
         */
        private suspend fun loadFromDisk() {
            val file = listFile()
            if (file.exists() && verifyChecksum(file.readText())) {
                val matcher = GfwListMatcher.parse(file.readText())
                activeMatcher = matcher
                _state.value = DomainListState.Ready(matcher, DomainListSource.DISK, settings.getDomainListLastUpdate())
            } else {
                file.delete()
                val matcher = GfwListMatcher.parse(BUILTIN_LIST)
                activeMatcher = matcher
                // 缓存被判无效后必须让 shouldRefresh() 返回 true, 否则旧时间戳会让内置清单
                // 一直用满 24 小时 (现场表现: 规则配了却始终不生效)。
                settings.setDomainListLastUpdate(0L)
                _state.value = DomainListState.Ready(matcher, DomainListSource.BUILTIN, null)
            }
        }

        /**
         * 从配置的 URL 拉取并应用新列表, 成功时持久化到磁盘。
         */
        suspend fun update(): DomainListState {
            _state.value = DomainListState.Loading
            return try {
                withContext(Dispatchers.IO) {
                    val url = settings.domainListUrl.first()
                    val raw = fetch(url)
                    val decoded = decodeBase64OrPlain(raw)
                    require(decoded.isNotBlank()) { "列表内容为空" }
                    // 拒绝 HTML 错误页 (网关/中间人常见响应), 防止恶意内容混入
                    require(!decoded.looksLikeHtml()) { "列表内容不是有效文本 (疑似 HTML 错误页)" }
                    val matcher = GfwListMatcher.parse(decoded)
                    require(matcher.ruleCount > 0) { "列表未包含任何有效规则" }
                    listFile().writeText(decoded)
                    writeChecksum(decoded)
                    settings.setDomainListLastUpdate(System.currentTimeMillis())
                    activeMatcher = matcher
                    DomainListState.Ready(matcher, DomainListSource.URL, settings.getDomainListLastUpdate()).also {
                        _state.value = it
                    }
                }
            } catch (e: CancellationException) {
                // 取消不是"列表更新失败": 吞掉会让 matcher 停在 null 视角并把取消误报成 Error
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

        /**
         * 持久化列表内容时记录 SHA-256 摘要, 用于加载时检测磁盘文件被篡改/损坏。
         */
        private fun writeChecksum(content: String) {
            checksumFile().writeText(sha256Hex(content))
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
