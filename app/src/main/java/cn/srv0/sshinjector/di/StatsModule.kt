package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.SettingsStatsListStore
import cn.srv0.sshinjector.domain.usecase.StatsListStore
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: 统计名单三键端口 → DataStore 实现。
 *
 * `SettingsDataStore` 本身仍由 [AppModule] 提供, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StatsModule {
    @Binds
    @Singleton
    abstract fun bindStatsListStore(impl: SettingsStatsListStore): StatsListStore
}
