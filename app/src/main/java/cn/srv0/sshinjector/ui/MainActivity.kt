package cn.srv0.sshinjector.ui

import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.ui.component.FloatingNavIcon
import cn.srv0.sshinjector.ui.component.HostKeyTrustDialog
import cn.srv0.sshinjector.ui.component.rememberClickGuard
import cn.srv0.sshinjector.ui.locale.LocaleManager
import cn.srv0.sshinjector.ui.navigation.AppNavGraph
import cn.srv0.sshinjector.ui.theme.SSHInjectorTheme
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel
import dagger.hilt.android.AndroidEntryPoint
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 单 Activity 宿主。
 *
 * onCreate 里给窗口加 `FLAG_SECURE`: 服务器列表、日志、主机指纹与密钥都不能被截图/录屏,
 * 最近任务缩略图同样被系统抹成空白。代价是用户自己也无法截图 (将来若要放开,
 * 应做成用户显式选择的设置项而不是直接删除)。它只拦系统的截屏/录屏/缩略图通道,
 * **挡不住 adb (可调试构建) 或 root** 直接读应用数据, 也挡不住拿另一台设备拍屏。
 *
 * `FLAG_SECURE` 是 per-window 的, 这里只作用于本 Activity 的窗口: Compose `AlertDialog`
 * (如 `HostKeyTrustDialog`)、Toast、通知栏都是独立窗口, **不保证继承**该标志。
 * 逐窗口的 PASS/FAIL 只由真机验收清单 S53 判定, 不许靠读代码记 PASS。
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    /**
     * 根级主机密钥确认的数据源。
     *
     * Activity 作用域 (ViewTreeViewModelStoreOwner 明确的那个): 对话框覆盖全部导航页,
     * 而待确认请求活在进程级闸门单例里, 与各页面自己的 MainViewModel 实例共享同一份状态。
     */
    private val viewModel: MainViewModel by viewModels()

    private fun applySavedLanguage() {
        val prefs = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val lang = prefs.getString("language", LocaleManager.LANGUAGE_SYSTEM) ?: LocaleManager.LANGUAGE_SYSTEM
        val locale =
            when (lang) {
                LocaleManager.LANGUAGE_CHINESE -> Locale.SIMPLIFIED_CHINESE
                LocaleManager.LANGUAGE_ENGLISH -> Locale.ENGLISH
                LocaleManager.LANGUAGE_RUSSIAN -> Locale.forLanguageTag("ru")
                else -> return
            }
        val config = resources.configuration
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocales(LocaleList(locale))
        } else {
            @Suppress("DEPRECATION")
            config.locale = locale
        }
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applySavedLanguage()
        super.onCreate(savedInstanceState)
        // 在 setContent 之前加, 首帧组合时就已生效 (FLAG_SECURE 是 API 1 起就有的窗口标志)。
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            SSHInjectorTheme { MainScreen(viewModel) }
        }
    }

    /**
     * 根级主机密钥确认框只在 Activity 可见时才能真正展示/作答: 回来就恢复提示。
     * 闸门默认**不可见** (fail closed): 这里是唯一打开点, 后台/开机自连在 onStart 之前
     * 一律快速失败; onStop 关闭后再次启动时也由这里配对恢复。
     */
    override fun onStart() {
        super.onStart()
        viewModel.setHostKeyTrustUiAvailable(true)
    }

    /**
     * 不可见 (home/最近任务/被全屏页面覆盖/锁屏) 时确认框既看不到也点不到:
     * 关掉闸门, 让当前请求按拒绝收尾、新请求 (后台重连/开机自连) 立即失败,
     * 而不是占着 KEX 线程等满 120s 超时。
     *
     * 配置变更 (旋转/深色模式/语言) 的 onStop 之后会立刻重建并 onStart, 那不是
     * "用户看不到": 跳过它, 待确认请求才能在重建后重新弹出同一个对话框
     * (真机矩阵要求"确认期间旋转屏幕 → 对话框重现")。
     */
    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.setHostKeyTrustUiAvailable(false)
        }
        super.onStop()
    }
}

@Composable
fun MainScreen(viewModel: MainViewModel) {
    val navController = rememberNavController()
    // 首次信任确认: 状态在进程级闸门单例里, Activity 重建后对话框会重现同一个请求。
    val pendingHostKeyTrust by viewModel.pendingHostKeyTrust.collectAsState()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    val navIcon: ImageVector = if (currentRoute == "settings") Icons.Filled.Home else Icons.Filled.Settings
    val navDesc: String =
        if (currentRoute == "settings") {
            stringResource(R.string.nav_main)
        } else {
            stringResource(R.string.nav_settings)
        }
    val guard = rememberClickGuard()

    var iconOffset by rememberSaveable(stateSaver = OffsetSaver) { mutableStateOf(Offset.Zero) }
    var screenBounds by remember { mutableStateOf(IntSize.Zero) }
    val buttonSizePx = with(LocalDensity.current) { 56.dp.roundToPx() }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .onSizeChanged { screenBounds = it },
    ) {
        AppNavGraph(
            navController = navController,
            modifier = Modifier.fillMaxSize(),
        )
        DraggableNavIcon(
            imageVector = navIcon,
            contentDescription = navDesc,
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(bottom = 24.dp, end = 16.dp)
                    .offset {
                        // 首次布局时 screenBounds 仍是 0: -(0 - buttonSize) > 0 会让
                        // coerceIn(min>max) 直接抛 IllegalArgumentException。
                        val maxOffsetX = -((screenBounds.width - buttonSizePx).coerceAtLeast(0))
                        val maxOffsetY = -((screenBounds.height - buttonSizePx).coerceAtLeast(0))
                        IntOffset(
                            iconOffset.x.roundToInt().coerceIn(maxOffsetX, 0),
                            iconOffset.y.roundToInt().coerceIn(maxOffsetY, 0),
                        )
                    },
            onDragDelta = { delta ->
                iconOffset =
                    Offset(
                        (iconOffset.x + delta.x).coerceIn(
                            -(screenBounds.width - buttonSizePx).toFloat(),
                            0f,
                        ),
                        (iconOffset.y + delta.y).coerceIn(
                            -(screenBounds.height - buttonSizePx).toFloat(),
                            0f,
                        ),
                    )
            },
            onClick = {
                guard {
                    if (navController.currentDestination?.route == "settings") {
                        navController.navigate("dashboard") {
                            launchSingleTop = true
                        }
                    } else {
                        navController.navigate("settings") {
                            launchSingleTop = true
                        }
                    }
                }
            },
        )
        // 根级确认框: 覆盖全部导航页 (含向导)。返回键/点外部 = 拒绝 (fail closed)。
        pendingHostKeyTrust?.let { pending ->
            HostKeyTrustDialog(
                presentation = pending.presentation,
                onDecision = { trusted ->
                    if (trusted) {
                        viewModel.approveHostKey(pending.requestId)
                    } else {
                        viewModel.rejectHostKey(pending.requestId)
                    }
                },
                onDismiss = { viewModel.rejectHostKey(pending.requestId) },
            )
        }
    }
}

@Composable
fun DraggableNavIcon(
    imageVector: ImageVector,
    contentDescription: String,
    onDragDelta: (Offset) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .pointerInput(Unit) {
                    detectTapGestures { onClick() }
                }.pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        onDragDelta(dragAmount)
                    }
                },
    ) {
        FloatingNavIcon(
            imageVector = imageVector,
            contentDescription = contentDescription,
        )
    }
}

/** Offset 非 Bundle 原生类型, 拆成 (x, y) 两个 Float 才能随 Activity 重建恢复拖拽位置。 */
private val OffsetSaver =
    listSaver<Offset, Float>(
        save = { listOf(it.x, it.y) },
        restore = { Offset(it[0], it[1]) },
    )
