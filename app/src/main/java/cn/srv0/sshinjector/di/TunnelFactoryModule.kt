package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.remote.tunnel.Socks5TunnelPluginFactory
import cn.srv0.sshinjector.domain.vpn.tunnel.TunnelPluginProvider
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey

/**
 * 隧道插件工厂的**领域端口**注册表 (B2 分层收敛)。
 *
 * 与 [TunnelModule] 的分工: `TunnelModule` 绑定 data 层的 `TunnelPluginFactory` 接口 (工厂自身类型),
 * 这里绑定 domain 端口 [TunnelPluginProvider] —— `TunnelManager` 只依赖后者, 于是
 * `domain` 不再 import `data.remote.tunnel.*`。插件实例仍由 `TunnelManager.startExit` 按出口创建。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class TunnelFactoryModule {
    @Binds @IntoMap
    @StringKey("socks5")
    abstract fun bindSocks5Provider(impl: Socks5TunnelPluginFactory): TunnelPluginProvider
}
