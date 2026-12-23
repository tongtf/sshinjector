package cn.srv0.sshinjector.domain.usecase

import cn.srv0.sshinjector.domain.repository.ProxyExitStore

/**
 * 兼容入口 (B2): 实现已迁至 `data/repository/ProxyExitRepositoryImpl`, 本名保留为领域端口
 * [ProxyExitStore] 的 typealias, 既有注入点/调用点 (含 companion 的
 * `countRulesReferencing`/`DEFAULT_PRIORITY`) 无需改动。新代码请直接依赖 [ProxyExitStore]。
 */
typealias ProxyExitRepository = ProxyExitStore
