package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.SettingsVpnSettingsStore
import cn.srv0.sshinjector.domain.usecase.VpnSettingsStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: VPN 会话装配的偏好键窄端口 → DataStore 实现。
 *
 * `SettingsDataStore` 本身是 `@Inject` 构造的单例, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class VpnSettingsModule {
    @Binds
    @Singleton
    abstract fun bindVpnSettingsStore(impl: SettingsVpnSettingsStore): VpnSettingsStore
}
