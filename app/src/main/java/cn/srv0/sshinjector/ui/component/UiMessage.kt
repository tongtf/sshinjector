package cn.srv0.sshinjector.ui.component

import androidx.annotation.StringRes
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect

/**
 * 用户可见的一次性消息: 资源 id + 格式化参数。
 *
 * ViewModel 拿不到 Context, 不能解析资源 (AGENTS「多语言」: 用户可见文案一律来自
 * `strings.xml`)。所以 ViewModel 只输出本类型, 由 Compose 侧 [resolve] 渲染。
 *
 * [Text] 只承载**动态文本** (异常 message / 远端进程返回的说明) —— 那不是本仓库里
 * 硬编码的文案, 无法也不该映射成资源。
 */
sealed interface UiMessage {
    data class Res(
        @StringRes val resId: Int,
        val args: List<Any> = emptyList(),
    ) : UiMessage

    data class Text(
        val text: String,
    ) : UiMessage
}

/** 组合期解析 (资源必须经 `stringResource`, 不能用 LocalContext)。 */
@Composable
@Suppress("SpreadOperator") // stringResource 只有 vararg 形式, 动态 List<Any> 只能展开; 按元数分派会为超出分支的参数引入崩溃或静默丢参
fun UiMessage.resolve(): String =
    when (this) {
        // 无参数时走单参重载: 含字面 `%` 的文案不会被 String.format 误解析
        is UiMessage.Res -> if (args.isEmpty()) stringResource(resId) else stringResource(resId, *args.toTypedArray())
        is UiMessage.Text -> text
    }

/**
 * 把 [messages] 逐条弹成 Snackbar。
 *
 * 队列而不是单槽: Snackbar 展示期间到达的消息不能在等待中被覆盖。每条消息带自增 token,
 * 于是连续两条相同文案也会各自弹出 (普通 `State` 的相等去重会吞掉第二条)。
 */
@Composable
fun UiMessageSnackbar(
    hostState: SnackbarHostState,
    messages: Flow<UiMessage>,
) {
    val queue = remember { mutableStateListOf<QueuedUiMessage>() }
    var nextToken by remember { mutableLongStateOf(0L) }
    LaunchedEffect(messages) {
        messages.collect { message ->
            nextToken += 1
            queue.add(QueuedUiMessage(nextToken, message))
        }
    }
    val head = queue.firstOrNull()
    if (head != null) {
        val text = head.message.resolve()
        LaunchedEffect(head) {
            hostState.showSnackbar(text)
            queue.remove(head)
        }
    }
}

private data class QueuedUiMessage(
    val token: Long,
    val message: UiMessage,
)
