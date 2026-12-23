package cn.srv0.sshinjector.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.fail

/**
 * ViewModel 测试的有界等待与收尾工具: 等状态 ([awaitState])、等通道值 ([awaitChannelValue])、
 * 等 Deferred ([awaitDeferred]) 与取消并排空作用域 ([cancelAndDrain])。
 *
 * 为什么共享: 同一份实现曾在 `DomainStatsViewModelTest` / `ResourceProfileViewModelTest`
 * (以及 KeyManager/MultiExit/MainViewModel 的测试) 里各抄一遍, 超时值还有 5s / 2s 两种。
 * 语义只维护这一处。
 *
 * **虚拟时钟 vs 真实时钟** (别去掉这里的分层):
 * - [MainDispatcherRule] 把 Main 换成 `StandardTestDispatcher`: `runTest` 里的
 *   `advanceTimeBy`/`runCurrent` 与 ViewModel 在 Main 上的协程都走**虚拟时间**;
 * - ViewModel 内部的 `withContext(Dispatchers.Default/IO)` 段跑在**真实线程**上, 虚拟时钟推不动。
 *   所以两个函数都把 `withTimeout` 放进 `withContext(Dispatchers.Default)`: 超时按**真实**毫秒计。
 *   若把 `withTimeout` 留在虚拟时钟上, `runTest` 会在测试体挂起时自动推进时间, 预算在真实线程
 *   完成前就被耗尽 -> 偶发假超时 (两个来源文件的注释都记录过这个实测)。
 *
 * 纪律: 全部有界 (超时即 `fail`, 不会挂死 CI); 不 sleep; 不用无界的 `first()`/`join()`。
 *
 * [DEFAULT_VIEW_MODEL_TIMEOUT_MS] 是两处来源文件的局部常量 `AWAIT_TIMEOUT_MS` 的原值 (5s);
 * 其它测试文件迁移过来时若原本用 2s, 显式传 `timeoutMs` 而不是改默认值。
 */
const val DEFAULT_VIEW_MODEL_TIMEOUT_MS: Long = 5_000

/**
 * 等 [state] 首次满足 [predicate] 的值, 最多等 [timeoutMs] (真实时间, 见文件 KDoc)。
 *
 * 只用于"结果由真实线程更新"的状态; 纯虚拟时钟可推进的变化不要用它, 直接
 * `advanceTimeBy`/`runCurrent` 后断言即可。超时抛 [AssertionError] 并带上描述与最后观测值
 * (原实现直接抛 `TimeoutCancellationException`, 失败信息里没有在等什么)。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 */
suspend fun <T> awaitState(
    state: StateFlow<T>,
    timeoutMs: Long = DEFAULT_VIEW_MODEL_TIMEOUT_MS,
    description: String = "ViewModel 状态",
    predicate: (T) -> Boolean,
): T =
    withContext(Dispatchers.Default) {
        try {
            withTimeout(timeoutMs) { state.first(predicate) }
        } catch (e: TimeoutCancellationException) {
            fail("awaitState 超时 (${timeoutMs}ms): $description 最后观测值: ${state.value}")
            throw e
        }
    }

/**
 * 取消 ViewModel 作用域并等它的子协程全部结束。
 *
 * 只 `cancel()` 不 join 会偶发失败 (实测 1/40): 在途 `withContext(Dispatchers.Default)` 的续体
 * 可能在下个用例的 `Dispatchers.resetMain()` 之后才回到 Main。join 之后取消链完整收尾;
 * 超时同样按真实时间计 (见文件 KDoc), 超时抛 [AssertionError]。
 *
 * @param description 失败信息里"在等哪个作用域收尾"的人话描述。
 */
suspend fun ViewModel.cancelAndDrain(
    timeoutMs: Long = DEFAULT_VIEW_MODEL_TIMEOUT_MS,
    description: String = "ViewModel 作用域",
) {
    viewModelScope.cancel()
    val job = viewModelScope.coroutineContext[Job] ?: return
    withContext(Dispatchers.Default) {
        try {
            withTimeout(timeoutMs) { job.join() }
        } catch (e: TimeoutCancellationException) {
            fail("cancelAndDrain 超时 (${timeoutMs}ms): $description 未在期限内结束")
            throw e
        }
    }
}

/**
 * 从 [channel] 取第一个值, 最多等 [timeoutMs] (真实时间, 见文件 KDoc)。
 *
 * 用于"值由真实线程投递到通道"的等待 (`KeyManagerViewModelTest` 的 error/success 通道就是
 * 这种形态): `runTest` 的虚拟时钟推不动真实线程, 所以与 [awaitState] 一样在
 * `Dispatchers.Default` 上按真实毫秒计时。超时抛 [AssertionError] 并带描述,
 * 不暴露裸 `TimeoutCancellationException`。
 *
 * 成功路径不推进虚拟时间; 通道的关闭与生产者的收尾仍由调用方负责。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 */
suspend fun <T> awaitChannelValue(
    channel: ReceiveChannel<T>,
    timeoutMs: Long = DEFAULT_VIEW_MODEL_TIMEOUT_MS,
    description: String = "Channel",
): T =
    withContext(Dispatchers.Default) {
        try {
            withTimeout(timeoutMs) { channel.receive() }
        } catch (e: TimeoutCancellationException) {
            fail("awaitChannelValue 超时 (${timeoutMs}ms): $description 未在期限内收到值")
            throw e
        }
    }

/**
 * 等 [deferred] 完成并返回它的值, 最多等 [timeoutMs] (真实时间, 见文件 KDoc)。
 *
 * 与 [awaitChannelValue] 同一分工: 完成方若在真实线程上 (`Dispatchers.IO` 里的
 * Keystore/文件操作), 虚拟时钟推不动它, 超时必须按真实毫秒计。超时抛 [AssertionError]
 * 并带描述, 不暴露裸 `TimeoutCancellationException`; Deferred 自身的失败原样上抛 (不是超时)。
 *
 * @param description 失败信息里"在等什么"的人话描述。
 */
suspend fun <T> awaitDeferred(
    deferred: Deferred<T>,
    timeoutMs: Long = DEFAULT_VIEW_MODEL_TIMEOUT_MS,
    description: String = "Deferred",
): T =
    withContext(Dispatchers.Default) {
        try {
            withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            fail("awaitDeferred 超时 (${timeoutMs}ms): $description 未在期限内完成")
            throw e
        }
    }
