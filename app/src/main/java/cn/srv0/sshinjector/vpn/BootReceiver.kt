package cn.srv0.sshinjector.vpn

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import cn.srv0.sshinjector.data.local.SettingsLastServerStore
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.repository.ServerStore
import cn.srv0.sshinjector.domain.usecase.VpnController
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.d(TAG, "Boot completed, checking auto-connect")

            // goAsync: 持有广播时间窗口, 防止 DataStore 首次初始化阻塞时协程未完成被终止
            val pendingResult = goAsync()
            val settings = SettingsDataStore(context)
            // 最后连接记录只经领域端口读取 (B2); 键与"清除 = 删键而不是写 0"的语义仍在 SettingsDataStore
            val lastServerStore = SettingsLastServerStore(settings)
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val autoConnect = settings.autoConnect.first()
                    if (autoConnect) {
                        val storedId = lastServerStore.lastServerId.first()
                        // 只有可能是真实 id 时才查库; null/非正数由策略直接给出 NoOp/Clear, 无需读取。
                        val existingIds =
                            if (storedId != null && storedId > 0) {
                                serverIds(context)
                            } else {
                                emptySet()
                            }
                        when (val resolution = resolveLastServerId(storedId, existingIds)) {
                            is LastServerResolution.Keep ->
                                startConnectService(context, resolution.id)
                            is LastServerResolution.Clear -> {
                                // 先清再跳过: 不清的话每次开机都会为同一个不存在的 id 启动一次注定失败的连接。
                                lastServerStore.clearLastServerId()
                                Log.w(TAG, "Stale last server id ${resolution.staleId}: auto-connect skipped")
                                VpnController.appLogThrottled(
                                    "开机自启跳过 · 上次连接的服务器已不存在 (id=${resolution.staleId}) — 记录已清除",
                                    level = LogLevel.WARNING,
                                    throttleKey = "开机自启跳过",
                                )
                            }
                            LastServerResolution.NoOp -> Unit
                        }
                    }
                } catch (e: Exception) {
                    // 设置读取失败 / 其它异常不得让开机广播崩溃
                    Log.w(TAG, "Boot auto-connect failed", e)
                    VpnController.appLogThrottled(
                        "开机自启失败 · ${e.message}",
                        level = LogLevel.WARNING,
                        throttleKey = "开机自启失败",
                    )
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    /** 当前服务器 id 集合 (boot 只在 IO 协程里读一次)。 */
    private suspend fun serverIds(context: Context): Set<Long> =
        EntryPointAccessors
            .fromApplication(context.applicationContext, BootAutoConnectEntryPoint::class.java)
            .serverStore()
            .getAllServers()
            .mapTo(mutableSetOf()) { it.id }

    /** 启动连接服务; 系统限制后台启动前台服务时降级为日志提示。 */
    private fun startConnectService(
        context: Context,
        serverId: Long,
    ) {
        val startIntent =
            Intent(context, SshVpnService::class.java).apply {
                action = SshVpnService.ACTION_CONNECT
                putExtra(SshVpnService.EXTRA_SERVER_ID, serverId)
            }
        try {
            context.startForegroundService(startIntent)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            // Android 12+ 后台启动前台服务受限 (开机自启场景常见): 不崩溃, 记日志
            Log.w(TAG, "startForegroundService not allowed on boot", e)
            VpnController.appLogThrottled(
                "开机自启被系统限制 · 无法启动前台服务 — 请手动打开应用连接",
                level = LogLevel.WARNING,
                throttleKey = "开机自启被系统限制",
            )
        }
    }

    private companion object {
        private const val TAG = "BootReceiver"
    }
}

/**
 * BootReceiver 由系统实例化 (不是 Hilt 注入类型): 在 IO 协程里通过入口点取 [ServerStore]
 * 校验 lastServerId, 避免把组件/数据库初始化挪到广播主线程。
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface BootAutoConnectEntryPoint {
    fun serverStore(): ServerStore
}
