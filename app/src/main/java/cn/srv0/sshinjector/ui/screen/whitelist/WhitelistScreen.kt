package cn.srv0.sshinjector.ui.screen.whitelist

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.BackNavIcon

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhitelistScreen(
    onNavigateBack: () -> Unit,
    onNavigateToSettings: () -> Unit = {},
    modifier: Modifier = Modifier,
    viewModel: WhitelistViewModel = hiltViewModel(),
) {
    var searchQuery by remember { mutableStateOf("") }
    var isSearchActive by remember { mutableStateOf(false) }
    var hideSystemApps by remember { mutableStateOf(true) }
    var filterMode by remember { mutableIntStateOf(WHITELIST_FILTER_ALL) }

    val enabledPackages by viewModel.enabledPackages.collectAsState()
    val dnsMode by viewModel.dnsMode.collectAsState()
    val allApps by viewModel.cachedApps.collectAsState()
    val loaded by viewModel.appsLoaded.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val loadFailed by viewModel.loadFailed.collectAsState()

    // 初始加载与"从系统设置/安装器返回"共用这一条路径: `loadApps` 只在 ViewModel 内起协程,
    // 真正的 PackageManager 全量扫描由 InstalledAppsSource 切到 Dispatchers.IO —— 主线程
    // 不再有任何扫描。清单已声明 QUERY_ALL_PACKAGES, 旧的主线程权限探测/权限页不可达, 已删除。
    LifecycleResumeEffect(Unit) {
        viewModel.loadApps()
        onPauseOrDispose {}
    }

    val filteredApps by remember(
        allApps,
        searchQuery,
        hideSystemApps,
        filterMode,
        enabledPackages,
    ) {
        derivedStateOf {
            filterWhitelistApps(
                allApps = allApps,
                searchQuery = searchQuery,
                hideSystemApps = hideSystemApps,
                filterMode = filterMode,
                enabledPackages = enabledPackages,
            )
        }
    }

    // 三个 chip 的计数口径见 countWhitelistFilters: 每个 chip 显示「切到那一页会看到多少行」。
    // 旧实现取当前页的 filteredApps.size, 「已选」页会把「全部」显示成已选数, 默认
    // hideSystemApps=true 下「系统」恒为 0 —— 计数与页面内容不一致。
    val filterCounts by remember(allApps, searchQuery, hideSystemApps, enabledPackages) {
        derivedStateOf {
            countWhitelistFilters(allApps, searchQuery, hideSystemApps, enabledPackages)
        }
    }

    // T-13: 全选状态由当前过滤集派生 (不再是一个永不消费的本地布尔)
    val allSelected = areAllSelected(filteredApps, enabledPackages)

    Scaffold(
        modifier = modifier,
        topBar = {
            WhitelistTopBar(
                searchQuery = searchQuery,
                onSearchQueryChange = { searchQuery = it },
                isSearchActive = isSearchActive,
                onSearchActiveChange = { isSearchActive = it },
                onNavigateBack = onNavigateBack,
                isLoading = isLoading,
                onRefresh = { viewModel.refreshApps() },
                hideSystemApps = hideSystemApps,
                onToggleHideSystemApps = { hideSystemApps = !hideSystemApps },
                allSelected = allSelected,
                onToggleSelectAll = {
                    viewModel.setPackagesEnabled(filteredApps, enabled = !allSelected)
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
        ) {
            WhitelistBanner(
                dnsMode = dnsMode,
                enabledPackages = enabledPackages,
                onNavigateToSettings = onNavigateToSettings,
            )

            WhitelistFilterRow(
                filterMode = filterMode,
                filterCounts = filterCounts,
                onFilterModeChange = { filterMode = it },
            )

            if (loadFailed) {
                WhitelistLoadFailedRow(onRetry = { viewModel.refreshApps() })
            }

            WhitelistAppList(
                loaded = loaded,
                apps = filteredApps,
                enabledPackages = enabledPackages,
                onToggle = { app, enabled ->
                    viewModel.togglePackage(
                        app.packageName,
                        app.name,
                        enabled,
                    )
                },
                onClearSearch = {
                    searchQuery = ""
                    isSearchActive = false
                },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WhitelistTopBar(
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    isSearchActive: Boolean,
    onSearchActiveChange: (Boolean) -> Unit,
    onNavigateBack: () -> Unit,
    isLoading: Boolean,
    onRefresh: () -> Unit,
    hideSystemApps: Boolean,
    onToggleHideSystemApps: () -> Unit,
    allSelected: Boolean,
    onToggleSelectAll: () -> Unit,
) {
    TopAppBar(
        title = {
            if (!isSearchActive) {
                Text(stringResource(R.string.whitelist_title))
            } else {
                TextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = {
                        Text(
                            stringResource(
                                R.string.whitelist_search_hint,
                            ),
                        )
                    },
                    singleLine = true,
                    leadingIcon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription =
                                stringResource(
                                    R.string.search,
                                ),
                        )
                    },
                    trailingIcon = {
                        IconButton(onClick = {
                            onSearchQueryChange("")
                            onSearchActiveChange(false)
                        }) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription =
                                    stringResource(
                                        R.string.close,
                                    ),
                            )
                        }
                    },
                )
            }
        },
        navigationIcon = {
            BackNavIcon(onNavigateBack)
        },
        actions = {
            if (!isSearchActive) {
                IconButton(onClick = { onSearchActiveChange(true) }) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription =
                            stringResource(
                                R.string.whitelist_search,
                            ),
                    )
                }
            }
            IconButton(
                onClick = onRefresh,
                enabled = !isLoading,
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription =
                        stringResource(
                            R.string.whitelist_refresh,
                        ),
                )
            }
            IconButton(onClick = onToggleHideSystemApps) {
                Text(
                    text =
                        if (hideSystemApps) {
                            stringResource(R.string.whitelist_show_system)
                        } else {
                            stringResource(R.string.whitelist_hide_system)
                        },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(onClick = onToggleSelectAll) {
                Icon(
                    imageVector =
                        if (allSelected) {
                            Icons.Default.Check
                        } else {
                            Icons.Default.Done
                        },
                    contentDescription =
                        if (allSelected) {
                            stringResource(R.string.whitelist_deselect_all)
                        } else {
                            stringResource(R.string.whitelist_select_all)
                        },
                )
            }
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ),
    )
}
