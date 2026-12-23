package cn.srv0.sshinjector.domain.repository

import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import kotlinx.coroutines.flow.Flow

/**
 * 服务器与白名单的领域端口 (B2)。
 *
 * 只声明调用方实际用到的成员; Room/DAO/实体映射由 `data/repository/ServerRepositoryImpl` 负责,
 * domain 不再依赖任何 data 实现。
 *
 * 兼容入口: 旧名 [cn.srv0.sshinjector.domain.usecase.ServerRepository] 是本接口的 typealias,
 * 既有注入点与调用点无需改动。新代码请直接依赖本接口。
 */
interface ServerStore {
    suspend fun getAllServers(): List<ServerConfig>

    val allServersFlow: Flow<List<ServerConfig>>

    val activeServerFlow: Flow<ServerConfig?>

    suspend fun getServerById(id: Long): ServerConfig?

    /**
     * 编辑/新建服务器并保留表单未展示的字段（已加密密码、指纹、DNS 模式等）。
     *
     * - existingId <= 0（-1 = 向导新建，0 = 新建页/脱离列表的空 id）一律视为新建;
     * - 既有行已被并发删除时抛 [IllegalStateException]（UI 不能当成功关页 —— R9）;
     * - 密码仅在表单提供时重新加密，否则原样保留已加密密文（字节稳定）;
     * - host/port 变化时清空已钉的主机指纹，让新主机重新走 TOFU;
     * - setAsDefault 为真时将该服务器设为唯一激活项 (单事务)。
     */
    suspend fun saveServerEdit(
        existingId: Long,
        incoming: ServerConfig,
        setAsDefault: Boolean = false,
    ): Long

    /** 启动期一次性迁移明文密码，返回真实更新行数（幂等）。 */
    suspend fun migrateLegacyPlaintextPasswords(): Int

    /** 清空服务器已落库的主机指纹（「重置指纹」用），使其下次连接回到 TOFU。 */
    suspend fun resetHostKeyFingerprint(serverId: Long)

    suspend fun deleteServer(id: Long)

    suspend fun setActiveServer(id: Long)

    suspend fun deactivateAllServers()

    val enabledWhitelistFlow: Flow<List<WhitelistApp>>

    suspend fun addToWhitelist(app: WhitelistApp)

    suspend fun removeFromWhitelist(packageName: String)

    /** 批量启用/取消，单事务只发射一次白名单变更。 */
    suspend fun setWhitelistPackages(
        apps: List<WhitelistApp>,
        enabled: Boolean,
    )

    suspend fun getEnabledPackageNames(): List<String>
}
