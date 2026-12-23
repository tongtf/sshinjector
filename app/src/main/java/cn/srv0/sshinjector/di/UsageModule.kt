package cn.srv0.sshinjector.di

import cn.srv0.sshinjector.data.local.RoomAppUsagePersistence
import cn.srv0.sshinjector.domain.vpn.AppUsagePersistence
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * B2 分层收敛: 应用用量持久化端口 → Room 实现。
 *
 * `AppUsageDao` 仍由 [AppModule] 提供, 本模块只负责端口绑定。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class UsageModule {
    @Binds
    @Singleton
    abstract fun bindAppUsagePersistence(impl: RoomAppUsagePersistence): AppUsagePersistence
}
