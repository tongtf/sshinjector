package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.repository.ServerStore

/**
 * 兼容入口 (B2): 实现已迁至 `data/repository/ServerRepositoryImpl`, 本名保留为领域端口
 * [ServerStore] 的 typealias, 既有注入点/调用点无需改动。新代码请直接依赖 [ServerStore]。
 */
typealias ServerRepository = ServerStore
