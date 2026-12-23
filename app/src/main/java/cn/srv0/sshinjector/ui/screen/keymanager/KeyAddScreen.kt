package cn.srv0.sshinjector.ui.screen.keymanager

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.data.remote.ssh.SshKeyManager
import cn.srv0.sshinjector.data.remote.ssh.newGeneratedKeyAlias
import cn.srv0.sshinjector.ui.component.BackNavIcon
import cn.srv0.sshinjector.ui.component.UiMessageSnackbar
import cn.srv0.sshinjector.ui.component.rememberFieldHintsEnabled

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KeyAddScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: KeyManagerViewModel = hiltViewModel(),
) {
    var showGenerateDialog by rememberSaveable { mutableStateOf(false) }
    var showImportDialog by rememberSaveable { mutableStateOf(false) }
    var generateAlgorithm by rememberSaveable { mutableIntStateOf(SshKeyManager.DEFAULT_ALGORITHM) }
    // 明文私钥刻意用 remember (不进 SavedState): 旋转会丢, 但绝不会被序列化落盘。
    var importedKey by remember { mutableStateOf("") }
    var importIsPublic by rememberSaveable { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    // T-24: 失败必须可见 (原实现无条件返回, 导入非法 PEM 时用户看不到任何反馈)
    UiMessageSnackbar(snackbarHostState, viewModel.error)
    // 只有真正写成功才返回, 失败留在本页可重试
    LaunchedEffect(Unit) {
        viewModel.success.collect { onNavigateBack() }
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.key_add_title)) },
                navigationIcon = {
                    BackNavIcon(onNavigateBack)
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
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
                    .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors =
                    CardDefaults.cardColors(
                        containerColor =
                            MaterialTheme.colorScheme.surfaceVariant
                                .copy(alpha = 0.5f),
                    ),
                onClick = { showGenerateDialog = true },
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(stringResource(R.string.key_generate), fontSize = 16.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.key_generate_desc),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors =
                    CardDefaults.cardColors(
                        containerColor =
                            MaterialTheme.colorScheme.surfaceVariant
                                .copy(alpha = 0.5f),
                    ),
                onClick = { showImportDialog = true },
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(stringResource(R.string.key_import), fontSize = 16.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.key_import_desc),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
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
                // 对话框一旦关闭就丢弃明文, 复制不留存
                importedKey = ""
                val alias = "imported_${System.currentTimeMillis()}"
                if (isPublic) {
                    viewModel.importPublicKey(alias, keyContent)
                } else {
                    viewModel.importPrivateKey(alias, keyContent, passphrase)
                }
            },
            onDismiss = {
                showImportDialog = false
                importedKey = ""
            },
            isPublic = importIsPublic,
            onIsPublicChange = { importIsPublic = it },
            keyContent = importedKey,
            onKeyContentChange = { importedKey = it },
        )
    }
}
