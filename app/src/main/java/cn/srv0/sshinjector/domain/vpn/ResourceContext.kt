package cn.srv0.sshinjector.domain.vpn

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 资源档位相关协作者的**打包入口** (P0-P3)。
 *
 * 为什么要打包: `TcpStateMachine` / `PacketProcessor` / `Socks5ProxyServer` / `VpnController`
 * 都要用到其中若干个; 逐个加构造参数会把这些类的参数表撑到 detekt 的 `LongParameterList`
 * 阈值以上, 而且每加一个功能就要改一遍所有构造点。打包后**只加一个参数**。
 *
 * 全部是单例, 生命周期 = 进程; 档位/配额的热更新通过 [limits] 的 `@Volatile` 字段完成,
 * 不需要重建本对象。
 */
@Singleton
class ResourceContext
    @Inject
    constructor(
        val limits: ResourceLimits,
        val arbiter: ResourceArbiter,
        val usage: AppUsageStore,
        val classifier: AppCategoryClassifier,
        val uidRegistry: AppUidRegistry,
    )
