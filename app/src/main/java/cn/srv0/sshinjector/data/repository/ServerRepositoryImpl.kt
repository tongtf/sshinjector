package cn.srv0.sshinjector.data.repository

import cn.srv0.sshinjector.data.local.dao.ServerDao
import cn.srv0.sshinjector.data.local.dao.WhitelistDao
import cn.srv0.sshinjector.data.local.entity.ServerEntity
import cn.srv0.sshinjector.data.local.entity.WhitelistAppEntity
import cn.srv0.sshinjector.data.remote.ssh.AesGcmCipher
import cn.srv0.sshinjector.data.remote.ssh.CredentialCrypto
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.WhitelistApp
import cn.srv0.sshinjector.domain.repository.ServerStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Date
import javax.inject.Inject
import javax.inject.Singleton

/** SQLite 单条语句的变量上限是 999, 批量白名单写入按此上限切分。 */
private const val WHITELIST_BATCH_SIZE = 500

/**
 * [ServerStore] 的 Room 实现 (B2)。
 *
 * 原 `domain/usecase/ServerRepository` 的全部行为原样迁入: 凭据加解密、编辑合并、
 * 明文密码迁移与白名单批量写入都在这里, domain 只保留端口。
 */
@Singleton
class ServerRepositoryImpl
    @Inject
    constructor(
        private val serverDao: ServerDao,
        private val whitelistDao: WhitelistDao,
        private val credentialCrypto: CredentialCrypto,
    ) : ServerStore {
        override suspend fun getAllServers(): List<ServerConfig> =
            withContext(Dispatchers.IO) {
                serverDao.getAllBlocking().map { it.toDomain(credentialCrypto) }
            }

        // F12-k: map 内含 Keystore 解密 — flowOn 把上游执行移出 Main
        override val allServersFlow: Flow<List<ServerConfig>> =
            serverDao
                .getAll()
                .map {
                    it.map { it.toDomain(credentialCrypto) }
                }.flowOn(Dispatchers.IO)

        override val activeServerFlow: Flow<ServerConfig?> =
            serverDao
                .getActive()
                .map {
                    it?.toDomain(credentialCrypto)
                }.flowOn(Dispatchers.IO)

        override suspend fun getServerById(id: Long): ServerConfig? =
            withContext(Dispatchers.IO) {
                serverDao.getByIdBlocking(id)?.toDomain(credentialCrypto)
            }

        /**
         * 编辑/新建服务器并保留表单未展示的字段（已加密密码、指纹、DNS 模式等）。
         *
         * 凭据加密与不可编辑字段保留统一收敛于此，UI 层不再直连 DAO：
         * - existingId <= 0（-1 = 向导新建，0 = 新建页/脱离列表的空 id）一律视为新建；
         *   否则加载既有实体并合并可编辑字段。
         * - 既有行已被并发删除时抛 [IllegalStateException]（旧实现静默返回 id，UI 当成功关页，
         *   用户以为改了其实什么都没落库 —— R9）。
         * - 密码仅在表单提供时重新加密，否则原样保留已加密密文（字节稳定）。
         * - host/port 变化时清空已钉的主机指纹，让新主机重新走 TOFU —— 旧指纹是按旧端点
         *   钉的，继续比对必然 CHANGED（或在并发 TOFU 回填下被复活）。
         * - setAsDefault 为真时将该服务器设为唯一激活项。
         */
        override suspend fun saveServerEdit(
            existingId: Long,
            incoming: ServerConfig,
            setAsDefault: Boolean,
        ): Long =
            withContext(Dispatchers.IO) {
                val entity: cn.srv0.sshinjector.data.local.entity.ServerEntity
                val baseId: Long
                var endpointChanged = false
                if (existingId <= 0L) {
                    entity = incoming.toEntity(credentialCrypto).copy(isActive = false)
                    baseId = -1L
                } else {
                    val existing =
                        serverDao.getByIdBlocking(existingId)
                            ?: error("服务器已被删除")
                    endpointChanged = existing.host != incoming.host || existing.port != incoming.port
                    // isActive 一律由事务决定: 关掉开关时必须真的取消激活 —— 旧实现
                    // `else existing.isActive` 让"设为默认"永远关不掉 (保存成功但 DB 仍是 1)。
                    entity = mergeForEdit(existing, incoming).copy(isActive = false)
                    baseId = existingId
                }
                // L7: 写入 + 激活 + 清指纹单事务 — 中途失败不会留下"存了但没激活"的半状态,
                // 换端点时旧指纹也不会在"写入后、清空"的窗口里被并发 TOFU 重新钉回。
                // 换 host/port 后旧指纹必须作废, 否则新主机按旧 (host, port) 的钉值比对必失败。
                serverDao.insertOrUpdateAndActivate(
                    entity,
                    baseId,
                    setAsDefault,
                    clearFingerprint = endpointChanged,
                )
            }

        /**
         * 编辑合并：以既有实体为基底，仅覆盖表单可编辑字段。密码仅在提供时重新加密，
         * 否则保留**真能解开**的密文（字节稳定）；存量明文（无 `enc:v1:` 前缀，或只有前缀却解不开）
         * 在下次保存时惰性重加密，读端仍兼容明文。仅看前缀是不够的：用户口令本就以 `enc:v1:`
         * 开头时会被误判成密文而原样保存，读端必然 decrypt 失败 = 凭据被抹掉。
         * keyAlgorithm/excludedRoutes/createdAt 等表单未展示字段全部沿用既有实体值
         * (Room 列保留, 不参与 domain 往返)。
         *
         * 主机指纹只在 host/port 未变时沿用：指纹是按旧 (host, port) 钉的，换主机后继续比对
         * 必然 CHANGED（或把新主机误当首次信任的旧记录），所以端点变化时清空，让新主机重新 TOFU。
         */
        private fun mergeForEdit(
            existing: ServerEntity,
            incoming: ServerConfig,
        ): ServerEntity {
            val endpointChanged = existing.host != incoming.host || existing.port != incoming.port
            return existing.copy(
                name = incoming.name,
                host = incoming.host,
                port = incoming.port,
                username = incoming.username,
                keyAlias = incoming.keyAlias,
                enableIPv6 = incoming.enableIPv6,
                mtu = incoming.mtu,
                keepAliveInterval = incoming.keepAliveInterval,
                socksPort = incoming.socksPort,
                password =
                    incoming.password?.let { credentialCrypto.encrypt(it) }
                        ?: existing.password?.takeIf { credentialCrypto.isStoredCiphertext(it) }
                        ?: existing.password?.let { credentialCrypto.encrypt(it) },
                hostKeyFingerprint = if (endpointChanged) null else existing.hostKeyFingerprint,
                updatedAt = Date(),
            )
        }

        /**
         * 启动期一次性迁移: 加密边界启用之前入库的**明文密码**补加密 (幂等, 应用启动时调用)。
         * 判定口径是"**不是真密文**": 没有 `enc:v1:` 前缀的明文, 以及只有前缀却解不开的
         * 历史明文都算待迁移 —— 后者若只按前缀跳过, 会永远以解不开的形态躺在库里 (认证失败)。
         * 读端虽兼容明文, 但明文躺在 SQLite 里对 root/adb backup/备份提取零成本 —
         * 迁移后统一为 enc:v1: 密文; 加密失败的行留待下次启动重试 (读端仍能用明文)。
         */
        override suspend fun migrateLegacyPlaintextPasswords(): Int =
            withContext(Dispatchers.IO) {
                val legacy =
                    serverDao.getAllBlocking().filter {
                        !it.password.isNullOrEmpty() && !credentialCrypto.isStoredCiphertext(it.password)
                    }
                var migrated = 0
                for (entity in legacy) {
                    // encrypt 写端不降级 (失败抛异常), 必须逐行兜住: 一行失败不能阻断其余行。
                    // 只更新密码列 (CAS): 整行 UPDATE 会与用户编辑并发, 无条件列更新会覆盖新密码。
                    try {
                        val oldPassword = entity.password ?: continue
                        credentialCrypto.encrypt(oldPassword)?.let { encrypted ->
                            migrated += serverDao.updatePasswordIfUnchanged(entity.id, oldPassword, encrypted)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // 留待下次启动重试 (读端仍兼容明文)
                    }
                }
                // 返回真实更新行数, 而不是候选数 (日志不能虚报迁移成功)
                migrated
            }

        /**
         * 清空服务器已落库的主机指纹（「重置指纹」用），使其下次连接回到 TOFU。
         * serverId <= 0（新建未保存）无 DB 行可清，直接跳过。
         */
        override suspend fun resetHostKeyFingerprint(serverId: Long) {
            if (serverId <= 0L) return
            withContext(Dispatchers.IO) {
                serverDao.clearHostKeyFingerprint(serverId)
            }
        }

        override suspend fun deleteServer(id: Long) {
            withContext(Dispatchers.IO) {
                serverDao.delete(id)
            }
        }

        override suspend fun setActiveServer(id: Long) {
            withContext(Dispatchers.IO) {
                serverDao.setActive(id)
            }
        }

        override suspend fun deactivateAllServers() {
            withContext(Dispatchers.IO) {
                serverDao.deactivateAll()
            }
        }

        // ===== 白名单 =====

        override val enabledWhitelistFlow: Flow<List<WhitelistApp>> =
            whitelistDao.getEnabled().map {
                it.map { it.toDomain() }
            }

        override suspend fun addToWhitelist(app: WhitelistApp) {
            withContext(Dispatchers.IO) {
                whitelistDao.insert(app.toEntity())
            }
        }

        override suspend fun removeFromWhitelist(packageName: String) {
            withContext(Dispatchers.IO) {
                whitelistDao.delete(packageName)
            }
        }

        /**
         * 批量启用/取消 (T-13)。单次事务只发射一次白名单变更, 避免「全选」把
         * `SshVpnService` 的 TUN 重建观察者打成几百连击。
         */
        override suspend fun setWhitelistPackages(
            apps: List<WhitelistApp>,
            enabled: Boolean,
        ) = withContext(Dispatchers.IO) {
            if (apps.isEmpty()) return@withContext
            // SQLite 单语句变量上限 999, 留出余量分批
            if (enabled) {
                apps.chunked(WHITELIST_BATCH_SIZE).forEach { chunk ->
                    whitelistDao.insertAll(chunk.map { it.toEntity() })
                }
            } else {
                apps.chunked(WHITELIST_BATCH_SIZE).forEach { chunk ->
                    whitelistDao.deleteAll(chunk.map { it.packageName })
                }
            }
        }

        override suspend fun getEnabledPackageNames(): List<String> =
            withContext(Dispatchers.IO) {
                whitelistDao.getEnabledPackageNames()
            }
    }

/**
 * 已落库的密码是否**真是**密文: 有 `enc:v1:` 线格式前缀, 且用当前密钥真能解开。
 *
 * 只看前缀会把"用户口令本就以 `enc:v1:` 开头"的历史明文误判成密文 —— 它永远解不开,
 * 于是写入端不再重加密、读端拿不到密码 (认证失败), 凭据等于被抹掉。真密文仍被识别为
 * 密文 (字节稳定, 不会二次加密)。
 */
private fun CredentialCrypto.isStoredCiphertext(stored: String?): Boolean =
    !stored.isNullOrEmpty() &&
        stored.startsWith(AesGcmCipher.ENCRYPTED_PREFIX) &&
        decrypt(stored) != null

private fun ServerEntity.toDomain(credentialCrypto: CredentialCrypto): ServerConfig =
    ServerConfig(
        id = id,
        name = name,
        host = host,
        port = port,
        username = username,
        keyAlias = keyAlias,
        keyAlgorithm =
            try {
                ServerConfig.KeyAlgorithm.valueOf(keyAlgorithm)
            } catch (_: Exception) {
                ServerConfig.KeyAlgorithm.ECDSA_P256
            },
        password = credentialCrypto.decrypt(password),
        isActive = isActive,
        createdAt = createdAt,
        updatedAt = updatedAt,
        connectTimeout = 10000,
        keepAliveInterval = keepAliveInterval,
        mtu = mtu,
        enableIPv6 = enableIPv6,
        excludedRoutes = parseJsonStringList(excludedRoutes),
        socksPort = socksPort,
        hostKeyFingerprint = hostKeyFingerprint,
    )

private fun ServerConfig.toEntity(credentialCrypto: CredentialCrypto): ServerEntity =
    ServerEntity(
        id = id,
        name = name,
        host = host,
        port = port,
        username = username,
        keyAlias = keyAlias,
        keyAlgorithm = keyAlgorithm.name,
        password = credentialCrypto.encrypt(password),
        isActive = isActive,
        mtu = mtu,
        keepAliveInterval = keepAliveInterval,
        enableIPv6 = enableIPv6,
        excludedRoutes = toJsonStringList(excludedRoutes),
        socksPort = socksPort,
        createdAt = createdAt,
        updatedAt = updatedAt,
        hostKeyFingerprint = hostKeyFingerprint,
    )

private fun parseJsonStringList(json: String?): List<String> {
    if (json.isNullOrEmpty()) return emptyList()
    return try {
        val array = JSONArray(json)
        (0 until array.length()).map { array.getString(it) }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun toJsonStringList(list: List<String>): String? {
    if (list.isEmpty()) return null
    return JSONArray(list).toString()
}

private fun WhitelistAppEntity.toDomain(): WhitelistApp =
    WhitelistApp(
        packageName = packageName,
        appName = appName,
        isEnabled = isEnabled,
        addedAt = addedAt,
    )

private fun WhitelistApp.toEntity(): WhitelistAppEntity =
    WhitelistAppEntity(
        packageName = packageName,
        appName = appName,
        isEnabled = isEnabled,
        addedAt = addedAt,
    )
