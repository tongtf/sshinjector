package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustCoordinator
import cn.srv0.sshinjector.data.remote.ssh.HostKeyTrustGate
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Provider
import javax.inject.Singleton

/**
 * 首次主机密钥信任 (TOFU → 显式确认) 的接线。
 *
 * 构造环: [HostKeyTrustCoordinator] 需要 UI 端口 (就是 [HostKeyTrustGate]),
 * 而 Gate 的 `cancelAll()` 又要回调协调器。打破方式 = Gate 只持有协调器的
 * **惰性提供者** ([Provider]): Gate 先建好, 协调器再以 Gate 为 UI 建好;
 * 运行期谁先被用到都不会死锁。
 *
 * [HostKeyTrustCoordinator] 同时是 JSch 侧的依赖 (`JschKnownHosts.KnownHostsHostKeyRepository`
 * 在 KEX 线程上 `runBlocking` 等它的有界结果), 所以必须是全进程单例:
 * 3 条 SSH 会话并行 KEX 时才能合并成一次确认、异指纹才能判冲突。
 */
@Module
@InstallIn(SingletonComponent::class)
object HostKeyTrustModule {
    @Provides
    @Singleton
    @Suppress("ktlint:standard:function-signature") // 单行签名 + 长表达式: 两条规则互斥
    fun provideHostKeyTrustGate(coordinator: Provider<HostKeyTrustCoordinator>): HostKeyTrustGate =
        HostKeyTrustGate { coordinator.get() }

    @Provides
    @Singleton
    fun provideHostKeyTrustCoordinator(gate: HostKeyTrustGate): HostKeyTrustCoordinator = HostKeyTrustCoordinator(gate)
}
