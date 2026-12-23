package cn.srv0.sshinjector.ui.screen.keymanager

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.deleteAllKeys
import cn.srv0.sshinjector.data.remote.ssh.newGeneratedKeyAlias
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.UiMessageSnackbar
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyManagerScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: KeyManagerViewModel = hiltViewModel(),
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val keys by viewModel.keys.collectAsState()
    val activeKey by viewModel.activeKey.collectAsState()

    var showGenerateDialog by remember { mutableStateOf(false) }
    var generateAlgorithm by remember { mutableIntStateOf(SshKeyManager.DEFAULT_ALGORITHM) }
    var importedKey by remember { mutableStateOf("") }
    var importIsPublic by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var showDeleteAllDialog by remember { mutableStateOf(false) }
    var keyToDelete by remember { mutableStateOf("") }

    // 私钥明文 (importedKey) 与导入类型是屏幕级状态: 对话框关闭后必须清空,
    // 且刻意留在 remember (不进 SavedState) —— 明文私钥不允许落盘。
    val clearImportDraft = {
        importedKey = ""
        importIsPublic = false
    }

    // 复制公钥的提示在「当前密钥」卡与列表行两处共用: 同一套成功/失败文案与 snackbar。
    val copyPublicKeyToClipboard: (String) -> Unit = { text ->
        val success = viewModel.copyPublicKey(text)
        val ok = context.resources.getString(R.string.dashboard_copy_success)
        val ko = context.resources.getString(R.string.dashboard_copy_failed)
        scope.launch {
            snackbarHostState.showSnackbar(if (success) ok else ko)
        }
    }

    LaunchedEffect(Unit) { viewModel.refresh() }
    UiMessageSnackbar(snackbarHostState, viewModel.error)

    Scaffold(
        topBar = {
            KeyManagerTopBar(
                onNavigateBack = onNavigateBack,
                onGenerate = { showGenerateDialog = true },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier =
                modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val key = activeKey
            if (key != null) {
                ActiveKeyCard(
                    key = key,
                    onCopy = { copyPublicKeyToClipboard(key.publicKey) },
                )
            }

            KeyActionCards(
                onGenerate = { showGenerateDialog = true },
                onImport = { showImportDialog = true },
            )

            SavedKeysCard(
                keys = keys,
                activeAlias = activeKey?.alias,
                onSelect = { alias -> viewModel.selectKey(alias) },
                onCopy = { publicKey -> copyPublicKeyToClipboard(publicKey) },
                onDelete = { alias ->
                    keyToDelete = alias
                    showDeleteDialog = true
                },
                onClearAll = { showDeleteAllDialog = true },
            )
        }

        if (showGenerateDialog) {
            GenerateKeyDialog(
                onConfirm = { algo ->
                    showGenerateDialog = false
                    viewModel.generateKeyPair(
                        newGeneratedKeyAlias("key_"),
                        algo,
                        false,
                    )
                },
                onDismiss = { showGenerateDialog = false },
                selectedAlgorithm = generateAlgorithm,
                onAlgorithmChange = { generateAlgorithm = it },
            )
        }

        if (showImportDialog) {
            ImportKeyDialog(
                hints = rememberFieldHintsEnabled(),
                onConfirm = { isPublic, keyContent, passphrase ->
                    showImportDialog = false
                    // 私钥明文只活在对话框打开期间: 提交即清, 重新打开不会回填
                    clearImportDraft()
                    val alias = "imported_${System.currentTimeMillis()}"
                    if (isPublic) {
                        viewModel.importPublicKey(alias, keyContent)
                    } else {
                        viewModel.importPrivateKey(alias, keyContent, passphrase)
                    }
                },
                onDismiss = {
                    showImportDialog = false
                    clearImportDraft()
                },
                isPublic = importIsPublic,
                onIsPublicChange = { importIsPublic = it },
                keyContent = importedKey,
                onKeyContentChange = { importedKey = it },
            )
        }

        if (showDeleteDialog) {
            DeleteKeyDialog(
                alias = keyToDelete,
                onConfirm = { alias ->
                    showDeleteDialog = false
                    scope.launch {
                        // 只有真正删除成功才提示; 失败已由 error 流弹出。
                        if (viewModel.deleteKey(alias).await()) {
                            snackbarHostState.showSnackbar(
                                context.resources.getString(R.string.key_deleted),
                            )
                        }
                    }
                },
                onDismiss = { showDeleteDialog = false },
            )
        }

        if (showDeleteAllDialog) {
            ClearAllKeysDialog(
                onConfirm = {
                    showDeleteAllDialog = false
                    scope.launch {
                        // 只有真正删除成功才提示; 失败已由 error 流弹出。
                        if (viewModel.deleteAllKeys().await()) {
                            snackbarHostState.showSnackbar(
                                context.resources.getString(R.string.key_cleared_all),
                            )
                        }
                    }
                },
                onDismiss = { showDeleteAllDialog = false },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyManagerTopBar(
    onNavigateBack: () -> Unit,
    onGenerate: () -> Unit,
) {
    TopAppBar(
        title = { Text(stringResource(R.string.key_title)) },
        navigationIcon = {
            BackNavIcon(onNavigateBack)
        },
        actions = {
            IconButton(onClick = onGenerate) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.key_generate),
                )
            }
        },
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.surface,
            ),
    )
}
