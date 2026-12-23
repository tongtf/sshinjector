package cn.srv0.sshinjector.ui.screen.routing

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.vpn.routing.RoutingProbe
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 规则编辑器 (设计 §13.3 + 2026-11-26 §B)。
 *
 * 两种视图共用同一份文本:
 * - **简单**: 默认出口 + 应用/域名例外, 每次编辑序列化回文本 (文本仍是唯一存储);
 * - **高级**: 原始文本 + 实时校验 + 测试框 + 应用选择器。
 *
 * 校验与匹配都直接调 `domain/vpn/routing` 的实现 —— UI 不复制任何判定逻辑, 否则
 * "UI 说命中、数据面走 default" 这类分歧无法靠肉眼发现。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MultiExitRulesScreen(
    onBack: () -> Unit,
    viewModel: MultiExitRulesViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var testQuery by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<RoutingProbe.Evaluation?>(null) }
    // 测试结论只对"评估时的那份文本"有效: 文本被编辑/导入/随模式切换重写后必须清空,
    // 否则会看到"新规则命中了旧出口"的假结论。键只取 text + mode 的具体值 ——
    // 无关字段变化 (应用列表加载完成等) 不会重启该 effect, 也就不会清掉刚跑出的结果。
    LaunchedEffect(state.text, state.mode) { testResult = null }
    var showAppPicker by remember { mutableStateOf(false) }
    var showDomainDialog by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }
    val showHints = rememberFieldHintsEnabled()
    val requestBack = {
        if (state.dirty) showDiscardDialog = true else onBack()
    }
    androidx.activity.compose.BackHandler(enabled = state.dirty) { showDiscardDialog = true }

    // 一次性提示: ViewModel 只存**资源键名**, 文案在这里解析 (i18n 硬要求: 不许硬编码中文)
    val savedLabel = stringResource(R.string.routing_saved)
    val unsupportedLabel = stringResource(R.string.routing_simple_unsupported)
    val domainInvalidLabel = stringResource(R.string.routing_domain_invalid)
    val importOkLabel = stringResource(R.string.routing_import_ok)
    val importFailedLabel = stringResource(R.string.routing_import_failed)
    val exportOkLabel = stringResource(R.string.routing_export_ok)
    val exportFailedLabel = stringResource(R.string.routing_export_failed)
    val saveFailedLabel = stringResource(R.string.routing_save_failed)

    LaunchedEffect(state.message) {
        val code = state.message ?: return@LaunchedEffect
        val text =
            when (code) {
                MultiExitRulesViewModel.MSG_SAVED -> savedLabel
                MultiExitRulesViewModel.MSG_SIMPLE_UNSUPPORTED -> unsupportedLabel
                MultiExitRulesViewModel.MSG_DOMAIN_INVALID -> domainInvalidLabel
                MultiExitRulesViewModel.MSG_IMPORT_OK -> importOkLabel
                MultiExitRulesViewModel.MSG_SAVE_FAILED -> saveFailedLabel
                else -> null
            }
        if (text != null) Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.consumeMessage()
    }

    // 导出: SAF 让用户自己选目录/文件名 (names 里的字面量不能进 SimpleDateFormat 模式,
    // 否则 `sshinjector` 中的 `i` 会被当模式字母抛 IllegalArgumentException)
    val exportLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            // SAF 可能是云盘/远程 provider: 读写必须离开主线程 (审计 P2)
            scope.launch {
                val ok =
                    try {
                        withContext(Dispatchers.IO) {
                            val text = viewModel.exportText()
                            context.contentResolver.openOutputStream(uri)?.use { stream ->
                                stream.write(text.toByteArray(Charsets.UTF_8))
                            } ?: error("openOutputStream returned null")
                        }
                        true
                    } catch (e: CancellationException) {
                        // 页面/作用域被取消时不是导出失败, 也不能把取消吞成一条"导出失败"的提示
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                Toast.makeText(context, if (ok) exportOkLabel else exportFailedLabel, Toast.LENGTH_SHORT).show()
            }
        }

    // 导入: 上限 64KB, 超出视为失败 (规则文本正常只有几 KB, 大文件一定是选错了)
    val importLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val text =
                    try {
                        withContext(Dispatchers.IO) { readTextLimited(context, uri, MAX_IMPORT_BYTES) }
                    } catch (e: CancellationException) {
                        // 取消不是"导入失败": 原样上抛, 由作用域收尾
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (text == null) {
                    Toast.makeText(context, importFailedLabel, Toast.LENGTH_SHORT).show()
                } else {
                    viewModel.applyImportedText(text)
                }
            }
        }

    if (showDiscardDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardDialog = false },
            title = { Text(stringResource(R.string.routing_discard_title)) },
            text = { Text(stringResource(R.string.routing_discard_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDiscardDialog = false
                        onBack()
                    },
                ) { Text(stringResource(R.string.routing_discard_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    val appNames = remember(state.apps) { state.apps.associate { it.packageName to it.name } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.multi_exit_rules)) },
                navigationIcon = { BackNavIcon(requestBack) },
                actions = {
                    TextButton(onClick = { viewModel.save() }, enabled = state.canSave) {
                        Text(stringResource(R.string.multi_exit_save))
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = state.mode == RulesEditorMode.SIMPLE,
                    onClick = { viewModel.setMode(RulesEditorMode.SIMPLE) },
                    label = { Text(stringResource(R.string.routing_mode_simple), fontSize = 12.sp) },
                )
                Spacer(Modifier.width(8.dp))
                FilterChip(
                    selected = state.mode == RulesEditorMode.ADVANCED,
                    onClick = { viewModel.setMode(RulesEditorMode.ADVANCED) },
                    label = { Text(stringResource(R.string.routing_mode_advanced), fontSize = 12.sp) },
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { importLauncher.launch(arrayOf("text/plain")) }) {
                    Text(stringResource(R.string.routing_import), fontSize = 12.sp)
                }
                TextButton(onClick = { exportLauncher.launch(routingFileName()) }) {
                    Text(stringResource(R.string.routing_export), fontSize = 12.sp)
                }
            }

            // 只有高级模式才可能"表达不了": 简单模式下文本必然来自 SimpleRoutingPolicyCodec
            if (state.mode == RulesEditorMode.ADVANCED && !state.simpleSupported) {
                Text(
                    stringResource(R.string.routing_simple_unsupported),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Spacer(Modifier.height(8.dp))

            when (state.mode) {
                RulesEditorMode.SIMPLE ->
                    SimpleRulesEditor(
                        state = state,
                        appNames = appNames,
                        onDefaultExit = viewModel::setDefaultExit,
                        onAppExit = viewModel::setAppExit,
                        onRemoveApp = viewModel::removeAppRoute,
                        onDomainExit = viewModel::setDomainExit,
                        onRemoveDomain = viewModel::removeDomainRoute,
                        onAddApp = { showAppPicker = true },
                        onAddDomain = { showDomainDialog = true },
                    )
                RulesEditorMode.ADVANCED ->
                    AdvancedRulesEditor(
                        hints = showHints,
                        state = state,
                        testQuery = testQuery,
                        testResult = testResult,
                        onTextChange = viewModel::updateText,
                        onTestQueryChange = { testQuery = it },
                        onRunTest = {
                            scope.launch {
                                // 评估期间文本被改掉的话, 结论对当前规则已无效 (LaunchedEffect 只清
                                // 已显示的结果, 清不掉在途返回), 所以回写前再比对一次。
                                val evaluatedText = state.text
                                val result = viewModel.test(testQuery)
                                if (state.text == evaluatedText) testResult = result
                            }
                        },
                        onOpenAppPicker = { showAppPicker = true },
                    )
            }
        }
    }

    if (showAppPicker) {
        AppPickerDialog(
            apps = state.apps,
            exits = state.exitOptions,
            onDismiss = { showAppPicker = false },
            onPick = { app, exitId ->
                if (state.mode == RulesEditorMode.SIMPLE) {
                    viewModel.addAppRoute(app.packageName, exitId)
                } else {
                    viewModel.appendAppRule(app.packageName, exitId)
                }
                showAppPicker = false
            },
        )
    }

    if (showDomainDialog) {
        AddDomainDialog(
            exits = state.exitOptions,
            onDismiss = { showDomainDialog = false },
            onConfirm = { domain, exitId ->
                viewModel.addDomainRoute(domain, exitId)
                showDomainDialog = false
            },
        )
    }
}

/** 导入上限 (字节): 规则文本正常只有几 KB, 超过一定是选错了文件。 */
private const val MAX_IMPORT_BYTES = 64 * 1024

/** 导出文件名: 时间戳模式里**不放任何字面量** (SimpleDateFormat 会把字母当模式)。 */
private fun routingFileName(): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    return "sshinjector-routing-$stamp.txt"
}

/** 读入 UTF-8 文本, 超过 [limit] 字节返回 null (导入失败)。 */
private fun readTextLimited(
    context: Context,
    uri: Uri,
    limit: Int,
): String? {
    val stream = context.contentResolver.openInputStream(uri) ?: return null
    return stream.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        String(out.toByteArray(), Charsets.UTF_8)
    }
}

private const val READ_BUFFER_BYTES = 8 * 1024
