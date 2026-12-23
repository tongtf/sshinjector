package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.SettingsRoutingTableSource
import cn.srv0.sshinjector.domain.vpn.routing.RoutingTableSource
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: 路由快照的偏好键端口 → DataStore 实现。
 *
 * `SettingsDataStore` 本身仍由 [AppModule] 提供, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RoutingTableModule {
    @Binds
    @Singleton
    abstract fun bindRoutingTableSource(impl: SettingsRoutingTableSource): RoutingTableSource
}
