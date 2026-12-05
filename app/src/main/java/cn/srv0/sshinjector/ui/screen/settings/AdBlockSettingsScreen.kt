package cn.srv0.sshinjector.ui.screen.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.local.AdBlockRemoteState
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.StatusRow
import cn.srv0.sshinjector.ui.component.formatTime
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AdBlockSettingsScreen(
    onNavigateBack: () -> Unit,
    viewModel: AdBlockSettingsViewModel = hiltViewModel(),
) {
    val rules by viewModel.rulesText.collectAsState()
    var draft by remember { mutableStateOf(rules) }
    LaunchedEffect(rules) {
        draft = rules
    }
    val query by viewModel.query.collectAsState()
    val visibleCount by viewModel.visibleRuleCount.collectAsState()
    val filteredLines by viewModel.filteredLines.collectAsState()
    // 命中行预览: ViewModel 已按搜索上限预截断, 这里再兜一层渲染上限 ——
    // 上千条 Text 一次性 compose 会明显掉帧 (保存/重置语义不受影响)。
    val matchPreview = remember(filteredLines) { filteredLines.take(FILTERED_MATCH_RENDER_LIMIT) }

    val remoteUrl by viewModel.remoteUrl.collectAsState()
    val refreshInterval by viewModel.refreshInterval.collectAsState()
    val remoteState by viewModel.remoteState.collectAsState()
    val remoteText by viewModel.remoteText.collectAsState()
    var urlInput by remember { mutableStateOf(remoteUrl) }
    LaunchedEffect(remoteUrl) {
        urlInput = remoteUrl
    }
    // 刷新间隔输入框: 编辑期间本地文本是唯一来源, 只在 IME 完成/失焦时提交并夹到 [MIN, MAX];
    // lastPersistedInterval 区分"自己刚写入的值"与外部变更, 避免持久值回流把正在输入的内容改写。
    val minIntervalMinutes = SettingsDataStore.MIN_ADBLOCK_REFRESH_MINUTES.toInt()
    val maxIntervalMinutes = SettingsDataStore.MAX_ADBLOCK_REFRESH_MINUTES.toInt()
    var intervalInput by remember { mutableStateOf(refreshInterval.toString()) }
    var lastPersistedInterval by remember { mutableStateOf(refreshInterval) }
    var intervalFocused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current

    fun commitInterval() {
        val parsed = intervalInput.toIntOrNull()
        val safe = (parsed ?: lastPersistedInterval).coerceIn(minIntervalMinutes, maxIntervalMinutes)
        intervalInput = safe.toString()
        if (safe != lastPersistedInterval) {
            lastPersistedInterval = safe
            viewModel.setRefreshInterval(safe)
        }
    }
    LaunchedEffect(refreshInterval) {
        // 只有持久值真的被外部改动 (非本输入框提交) 时才回写, 否则会与用户的击键互相覆盖。
        if (refreshInterval != lastPersistedInterval) {
            lastPersistedInterval = refreshInterval
            intervalInput = refreshInterval.toString()
        }
    }
    val intervalValue = intervalInput.toIntOrNull()
    val intervalInvalid =
        !intervalFocused &&
            (intervalValue == null || intervalValue !in minIntervalMinutes..maxIntervalMinutes)

    val totalRules =
        remember(rules, remoteText) { countVisibleRules(rules) + countVisibleRules(remoteText) }

    var showHelp by remember { mutableStateOf(false) }

    val showHints = rememberFieldHintsEnabled()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_ad_block)) },
                navigationIcon = {
                    BackNavIcon(onNavigateBack)
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text =
                    if (query.isBlank()) {
                        stringResource(R.string.settings_ad_block_count, totalRules)
                    } else {
                        stringResource(R.string.settings_ad_block_filtered, visibleCount, totalRules)
                    },
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        stringResource(R.string.settings_ad_block_remote_url),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.settings_ad_block_remote_desc),
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_ad_block_remote_hint)) },
                        supportingText =
                            if (showHints) {
                                { Text(stringResource(R.string.adblock_remote_url_help)) }
                            } else {
                                null
                            },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = { viewModel.saveRemoteUrlAndRefresh(urlInput) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.settings_ad_block_remote_save))
                        }
                        TextButton(onClick = { viewModel.resetRemoteUrlToDefault() }) {
                            Text(stringResource(R.string.settings_ad_block_reset_default))
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = intervalInput,
                        onValueChange = { newValue -> intervalInput = newValue.filter { it.isDigit() } },
                        singleLine = true,
                        label = { Text(stringResource(R.string.settings_ad_block_refresh_interval_label)) },
                        supportingText =
                            if (showHints || intervalInvalid) {
                                { Text(stringResource(R.string.adblock_refresh_interval_help)) }
                            } else {
                                null
                            },
                        isError = intervalInvalid,
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                imeAction = ImeAction.Done,
                            ),
                        keyboardActions =
                            KeyboardActions(
                                onDone = {
                                    commitInterval()
                                    focusManager.clearFocus()
                                },
                            ),
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .onFocusChanged { state ->
                                    if (intervalFocused && !state.isFocused) commitInterval()
                                    intervalFocused = state.isFocused
                                },
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.refreshNow() },
                        enabled = remoteState !is AdBlockRemoteState.Loading,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.settings_ad_block_refresh_now))
                    }
                    Spacer(Modifier.height(12.dp))
                    when (val s = remoteState) {
                        AdBlockRemoteState.Idle ->
                            if (remoteUrl.isBlank()) {
                                Text(
                                    stringResource(R.string.settings_ad_block_remote_desc),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        AdBlockRemoteState.Loading ->
                            StatusRow(
                                stringResource(R.string.settings_ad_block_status),
                                stringResource(R.string.settings_ad_block_status_loading),
                            )
                        is AdBlockRemoteState.Ready ->
                            StatusRow(
                                stringResource(R.string.settings_ad_block_status),
                                stringResource(
                                    R.string.settings_ad_block_status_loaded,
                                    s.updatedAt?.let(::formatTime) ?: "?",
                                ),
                            )
                        is AdBlockRemoteState.Error ->
                            StatusRow(
                                stringResource(R.string.settings_ad_block_status),
                                stringResource(R.string.settings_ad_block_status_failed, s.message),
                            )
                    }
                }
            }

            OutlinedTextField(
                value = query,
                onValueChange = { viewModel.setQuery(it) },
                label = { Text(stringResource(R.string.settings_ad_block_search)) },
                placeholder = { Text(stringResource(R.string.settings_ad_block_search_hint)) },
                singleLine = true,
                maxLines = 1,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = { showHelp = !showHelp }) {
                    Text(stringResource(R.string.settings_ad_block_help_toggle))
                }
            }
            if (showHelp) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            stringResource(R.string.settings_ad_block_editor_desc),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                        HelpLine(stringResource(R.string.settings_ad_block_help_suffix))
                        HelpLine(stringResource(R.string.settings_ad_block_help_comment))
                        HelpLine(stringResource(R.string.settings_ad_block_help_exception))
                    }
                }
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(stringResource(R.string.settings_ad_block_editor_label)) },
                minLines = 10,
                maxLines = 20,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = { viewModel.setRules(draft) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.settings_ad_block_save))
                }
                TextButton(onClick = { viewModel.resetToDefault() }) {
                    Text(stringResource(R.string.settings_ad_block_reset_default))
                }
            }

            if (query.isNotBlank() && filteredLines.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            stringResource(R.string.settings_ad_block_matches),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        // 随外层主可滚Column整体滚动; 内部不再嵌套verticalScroll(否则触发 infinite-height crash)
                        Column {
                            matchPreview.forEach { line ->
                                Text(
                                    text = line,
                                    fontSize = 12.sp,
                                    fontFamily = FontFamily.Monospace,
                                    modifier = Modifier.padding(vertical = 2.dp),
                                )
                            }
                        }
                        if (visibleCount > matchPreview.size) {
                            // 命中过多时只渲染前 N 条, 复用"命中 N / 共 M"文案提示还有多少未展示。
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text =
                                    stringResource(
                                        R.string.settings_ad_block_filtered,
                                        matchPreview.size,
                                        visibleCount,
                                    ),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

/** 搜索命中行的渲染上限 (与 ViewModel 的搜索上限同量级); 计数与保存语义不受影响。 */
private const val FILTERED_MATCH_RENDER_LIMIT = 200

private fun countVisibleRules(text: String): Int {
    var n = 0
    for (line in text.lineSequence()) {
        val t = line.trim()
        if (t.isEmpty() || t.startsWith("!") || t.startsWith("[")) continue
        n++
    }
    return n
}

@Composable
private fun HelpLine(text: String) {
    Text(
        text = "• $text",
        fontSize = 13.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
