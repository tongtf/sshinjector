package cn.srv0.sshinjector.ui.screen.whitelist

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.usecase.ServerRepository
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.ui.viewmodel.LogLevel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

@HiltViewModel
class WhitelistViewModel
    @Inject
    constructor(
        private val serverRepository: ServerRepository,
        private val installedAppsSource: InstalledAppsSource,
        private val settingsDataStore: SettingsDataStore,
    ) : ViewModel() {
        private val _enabledPackages = MutableStateFlow<Set<String>>(emptySet())
        val enabledPackages: StateFlow<Set<String>> = _enabledPackages.asStateFlow()

        // 应用列表缓存
        private val _cachedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
        val cachedApps: StateFlow<List<InstalledApp>> = _cachedApps.asStateFlow()

        private val _appsLoaded = MutableStateFlow(false)
        val appsLoaded: StateFlow<Boolean> = _appsLoaded.asStateFlow()

        /** 最近一次扫描是否失败: 失败仍置 [appsLoaded] (避免永久转圈), 但页面要给出重试提示。 */
        private val _loadFailed = MutableStateFlow(false)
        val loadFailed: StateFlow<Boolean> = _loadFailed.asStateFlow()

        /**
         * 应用列表是否在加载中。页面据此禁用刷新按钮 —— 刷新与首次加载都会走
         * [loadApps] 的在途闸, 但按钮本身要给出可见反馈 (否则连点两次看起来像没反应)。
         */
        private val _isLoading = MutableStateFlow(false)
        val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

        /**
         * 在途的应用列表加载任务。`PackageManager` 全量扫描可能耗时几百毫秒, 期间用户下拉刷新 /
         * 重进页面会再发一次 —— 两次结果完成的先后不确定, 后写的会覆盖先写的 (列表闪回旧数据)。
         * 只保留一个在途任务, 重复请求直接忽略 (缓存由 [InstalledAppsSource] 兜底)。
         */
        private var loadJob: Job? = null

        /** 当前连接模式: 白名单只在 [DNS_MODE_WHITELIST] 下生效, 页面需要据此提示。 */
        private val _dnsMode = MutableStateFlow(0)
        val dnsMode: StateFlow<Int> = _dnsMode.asStateFlow()

        /**
         * 白名单写路径的唯一串行闸 ([togglePackage] / [setPackagesEnabled])。
         *
         * 每条写都是「读当前集合 → 算增量 → 落库」, 而批量写是分块的 `insertAll` / `deleteAll`
         * (见 `ServerRepository.setWhitelistPackages`), 耗时可达数秒。并发执行时, 用户刚点掉的应用
         * 会被「全选」晚提交的分块插回去 (单条 delete 先落库、批量 insert 后落库 → 静默复原)。
         * 所有写共用这把锁, 落库顺序 = 调用顺序; 锁内才读 [_enabledPackages], 排队期间的批量写
         * 可能已经改过集合, 用调用时的快照会重复或反向落库。
         *
         * 初始化里的 flow 收集只读状态、**不进锁** —— 它只是把 DB 的权威结果同步给 UI, 进锁会被
         * 长事务卡住 (而且收集器拿锁等自己触发的流发射没有意义)。
         */
        private val writeMutex = Mutex()

        init {
            viewModelScope.launch {
                settingsDataStore.dnsMode.collect { _dnsMode.value = it }
            }
            viewModelScope.launch {
                serverRepository.enabledWhitelistFlow.collect { list ->
                    _enabledPackages.value = list.map { it.packageName }.toSet()
                }
            }
        }

        fun togglePackage(
            packageName: String,
            appName: String,
            enabled: Boolean,
        ) {
            viewModelScope.launch {
                writeMutex.withLock {
                    // 锁内取最新集合: 排在前面的批量写可能已经把它落成目标状态, 此时不该再写一次
                    // (否则一次「取消」可能被更早排队的「全选」覆盖成重新启用)。
                    val alreadyEnabled = packageName in _enabledPackages.value
                    if (enabled == alreadyEnabled) return@withLock
                    if (enabled) {
                        serverRepository.addToWhitelist(WhitelistApp(packageName = packageName, appName = appName))
                    } else {
                        serverRepository.removeFromWhitelist(packageName)
                    }
                }
            }
        }

        /**
         * 对「当前过滤集」批量启用/取消 (T-13 全选/反选)。
         *
         * **必须一次事务写完**: 逐条写会让 `enabledWhitelistFlow` 逐条发射, 而
         * `SshVpnService` 的观察者是 `collectLatest { rebuildVpnInterfaceInternal() }` ——
         * 全选几百个应用就会重建几百次 TUN (并与 disconnect 抢 `connectMutex`)。
         *
         * 也走 [_writeMutex]: 批量事务可能与单条 [togglePackage] 交错落库。锁内按最新集合只提交
         * **与目标状态不同**的条目, 等待期间已被单条写处理过的应用不会被这一次批量写覆盖。
         */
        fun setPackagesEnabled(
            apps: List<InstalledApp>,
            enabled: Boolean,
        ) {
            if (apps.isEmpty()) return
            viewModelScope.launch {
                writeMutex.withLock {
                    val current = _enabledPackages.value
                    val delta =
                        apps
                            .asSequence()
                            .distinctBy { it.packageName }
                            .filter { (it.packageName in current) != enabled }
                            .map { WhitelistApp(packageName = it.packageName, appName = it.name) }
                            .toList()
                    if (delta.isEmpty()) return@withLock
                    serverRepository.setWhitelistPackages(delta, enabled = enabled)
                }
            }
        }

        /**
         * 加载应用列表 (缓存与多出口应用选择器共用, 见 [InstalledAppsSource])。
         *
         * 失败必须自己收住: `PackageManager` 抛异常若逃出 `viewModelScope`, 协程直接结束,
         * `_appsLoaded` 永远停在 false → 页面永远转圈。失败时保留上次结果并照常置
         * [appsLoaded], 用户可显式刷新重试。
         *
         * @param forceRefresh 是否强制刷新缓存
         */
        fun loadApps(forceRefresh: Boolean = false) {
            if (loadJob?.isActive == true) return
            loadJob =
                viewModelScope.launch {
                    _isLoading.value = true
                    _loadFailed.value = false
                    try {
                        _cachedApps.value = installedAppsSource.load(forceRefresh)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        _loadFailed.value = true
                        VpnController.appLogThrottled(
                            "应用列表加载失败 · ${e.message} — 保留上次结果, 可下拉刷新重试",
                            level = LogLevel.WARNING,
                            throttleKey = "应用列表加载失败",
                        )
                    } finally {
                        _appsLoaded.value = true
                        _isLoading.value = false
                    }
                }
        }

        /**
         * 强制刷新应用列表
         */
        fun refreshApps() {
            loadApps(forceRefresh = true)
        }
    }

// ===== 纯过滤/选择逻辑 (无 Android 依赖, 便于 JVM 单测) =====

/** 滤器: 全部应用 */
internal const val WHITELIST_FILTER_ALL = 0

/** 滤器: 仅已选 (白名单内) 应用 */
internal const val WHITELIST_FILTER_SELECTED = 1

/** 滤器: 仅系统应用 */
internal const val WHITELIST_FILTER_SYSTEM = 2

/**
 * 应用列表过滤 (纯函数)。
 *
 * T-19: `hideSystemApps` 只作用于「全部/已选」两个滤器 —— 选「系统应用」时必须能看到系统项,
 * 否则默认 `hideSystemApps=true` 与 `filterMode==2` 互斥, 列表恒空、系统应用永远无法勾选。
 */
internal fun filterWhitelistApps(
    allApps: List<InstalledApp>,
    searchQuery: String,
    hideSystemApps: Boolean,
    filterMode: Int,
    enabledPackages: Set<String>,
): List<InstalledApp> {
    var list =
        if (searchQuery.isBlank()) {
            allApps
        } else {
            allApps.filter { it.name.contains(searchQuery, ignoreCase = true) }
        }
    if (hideSystemApps && filterMode != WHITELIST_FILTER_SYSTEM) list = list.filter { !it.isSystem }
    when (filterMode) {
        WHITELIST_FILTER_SELECTED -> list = list.filter { it.packageName in enabledPackages }
        WHITELIST_FILTER_SYSTEM -> list = list.filter { it.isSystem }
    }
    return list
}

/**
 * 「全选」按钮状态: 由**当前过滤集**与已选集合派生 (T-13)。
 * 过滤集为空时恒为 false —— 全选/反选对空集无意义。
 */
internal fun areAllSelected(
    filtered: List<InstalledApp>,
    enabledPackages: Set<String>,
): Boolean = filtered.isNotEmpty() && filtered.all { it.packageName in enabledPackages }

/** 三个滤器 chip 的计数 (纯数据, 与页面渲染解耦便于单测)。 */
internal data class WhitelistFilterCounts(
    val all: Int,
    val selected: Int,
    val system: Int,
)

/**
 * 滤器 chip 的计数口径: 每个 chip 显示「切到那一页会看到多少行」。
 *
 * - [WhitelistFilterCounts.all]: 当前搜索与系统开关下「全部」页的行数;
 * - [WhitelistFilterCounts.system]: 当前搜索命中的系统应用数。**刻意不受 `hideSystemApps` 影响** ——
 *   系统页本来就绕过该开关 (见 [filterWhitelistApps]), 用 `filteredApps.count { isSystem }` 在默认
 *   `hideSystemApps=true` 时会把「系统」页显示成 0;
 * - [WhitelistFilterCounts.selected]: 已选包总数, 是白名单的全局事实, 不随搜索/滤器/系统开关变化。
 *
 * 旧实现直接取当前页的 `filteredApps.size`, 在「已选」页会把「全部」显示成已选数, 三个数字
 * 互不同源 —— 本次统一成「每个 chip 的口径固定」。
 */
internal fun countWhitelistFilters(
    allApps: List<InstalledApp>,
    searchQuery: String,
    hideSystemApps: Boolean,
    enabledPackages: Set<String>,
): WhitelistFilterCounts =
    WhitelistFilterCounts(
        all =
            filterWhitelistApps(
                allApps = allApps,
                searchQuery = searchQuery,
                hideSystemApps = hideSystemApps,
                filterMode = WHITELIST_FILTER_ALL,
                enabledPackages = enabledPackages,
            ).size,
        selected = enabledPackages.size,
        system =
            filterWhitelistApps(
                allApps = allApps,
                searchQuery = searchQuery,
                hideSystemApps = hideSystemApps,
                filterMode = WHITELIST_FILTER_SYSTEM,
                enabledPackages = enabledPackages,
            ).size,
    )
