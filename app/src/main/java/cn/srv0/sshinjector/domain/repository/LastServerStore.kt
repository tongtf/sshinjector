package cn.srv0.sshinjector.domain.repository

import kotlinx.coroutines.flow.Flow

/**
 * "最后连接服务器"记录的领域端口 (B2 分层收敛)。
 *
 * 只声明调用方实际用到的成员: [cn.srv0.sshinjector.domain.usecase.ServerDeleter]
 * 删除服务器时需要读取当前值、并在被删的正是它时清除;
 * [cn.srv0.sshinjector.vpn.SshVpnService] 在连接/切换成功后写入、用户主动断开时清除;
 * [cn.srv0.sshinjector.vpn.BootReceiver] 开机时读取续连。
 * 存储键与"清除 = 删键而不是写 0"的语义由 data 层实现保证, domain 不感知 DataStore。
 */
interface LastServerStore {
    /** 最后连接的服务器 id; null = 从未连接 (键不存在)。 */
    val lastServerId: Flow<Long?>

    /** 记录最后连接的服务器 (连接成功 / 切换成功后写入)。 */
    suspend fun setLastServerId(id: Long)

    /** 清除记录: **删键**, 不写 0 (写 0 会让消费方拿到一个看起来像服务器 id 的值)。 */
    suspend fun clearLastServerId()
}
