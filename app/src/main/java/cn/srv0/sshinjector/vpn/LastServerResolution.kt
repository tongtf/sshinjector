package cn.srv0.sshinjector.vpn

/**
 * 开机自启前对 `lastServerId` 的校验结果 (纯策略, 单测 [LastServerBootstrapTest])。
 *
 * 背景: `lastServerId` 只是 DataStore 里的一个数字, 它指向的服务器行可能已经在两次开机之间
 * 被删除 (删除入口会尽力清它, 但进程死亡 / 清理自身失败仍会留下悬空值)。旧实现只看
 * `id > 0` 就直接发 `ACTION_CONNECT`, 于是每次开机都为同一个不存在的 id 启动一次注定失败的
 * 连接, 且记录永不清除。本策略把"是否存在"作为唯一判据。
 */
internal sealed interface LastServerResolution {
    /** 记录有效: 按原行为用 [id] 自连。 */
    data class Keep(
        val id: Long,
    ) : LastServerResolution

    /** 记录悬空 (或非正数脏值): 先清除记录再跳过自连; 清一次后下次开机就是 [NoOp]。 */
    data class Clear(
        val staleId: Long,
    ) : LastServerResolution

    /** 没有记录: 不自连, 也**不写盘**。 */
    data object NoOp : LastServerResolution
}

/**
 * 只按**存在性**判定 `storedId` (id 删除后可能被新服务器复用, 策略不关心它现在属于谁):
 * - `null` → [LastServerResolution.NoOp] (没有记录, 无写入);
 * - `<= 0` → [LastServerResolution.Clear] (0/负数永远不是真实行 id; 存储契约是"清除 = 删键,
 *   不写 0", 持久化的非正值只可能是脏数据, 顺手自愈成"无记录");
 * - 在 [existingIds] 里 → [LastServerResolution.Keep];
 * - 否则 → [LastServerResolution.Clear] (悬空 id)。
 *
 * [existingIds] 是当前服务器的全部 id (真实行 id 恒为正)。
 */
internal fun resolveLastServerId(
    storedId: Long?,
    existingIds: Set<Long>,
): LastServerResolution =
    when {
        storedId == null -> LastServerResolution.NoOp
        storedId <= 0L -> LastServerResolution.Clear(storedId)
        storedId in existingIds -> LastServerResolution.Keep(storedId)
        else -> LastServerResolution.Clear(storedId)
    }
