package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.SettingsRoutingTextStore
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTextStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: 多出口规则文本端口 → DataStore 实现。
 *
 * `SettingsDataStore` 本身仍由 [AppModule] 提供, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RoutingModule {
    @Binds
    @Singleton
    abstract fun bindRoutingTextStore(impl: SettingsRoutingTextStore): RoutingTextStore
}
