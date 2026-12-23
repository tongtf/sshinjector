package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.SettingsLastServerStore
import cn.srv0.sshinjector.domain.repository.LastServerStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: "最后连接服务器"记录端口 → DataStore 实现。
 *
 * `SettingsDataStore` 本身是 `@Inject` 构造的单例, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class LastServerModule {
    @Binds
    @Singleton
    abstract fun bindLastServerStore(impl: SettingsLastServerStore): LastServerStore
}
