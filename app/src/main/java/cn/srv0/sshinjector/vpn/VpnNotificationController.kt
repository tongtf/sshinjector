package cn.srv0.sshinjector.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.ServiceCompat
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.model.ServerConfig
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.ui.StatusDisplay

/**
 * 前台服务通知的唯一出口: channel 创建 / `startForeground` (API 33/34 类型收敛) / 文案刷新。
 *
 * 从 `SshVpnService` 原样迁出 (行为零变化), 只把 `Context`/当前配置改成构造注入 ——
 * 通知相关的状态 (NotificationManager / channel / 通知 id) 全部跟着代码走, 服务壳不再持有。
 */
internal class VpnNotificationController(
    private val service: Service,
    private val currentConfig: () -> ServerConfig?,
) {
    private val notificationManager: NotificationManager? =
        service.getSystemService(NotificationManager::class.java)

    fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "VPN Service",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = service.getString(R.string.notification_channel_description)
                setShowBadge(false)
            }
        notificationManager?.createNotificationChannel(channel)
    }

    /**
     * 连接动作到达时的"占位前台": 此刻还没有真实配置与状态, 但系统要求 5s 内
     * `startForeground`, 因此用占位配置 + [connectingLabel]。
     */
    fun startForegroundConnecting() {
        val notification =
            buildNotification(
                ServerConfig(
                    name = "SSHInjector",
                    host = "",
                    username = "",
                    keyAlias = "",
                ),
                connectingLabel(),
            )
        startForegroundCompat(notification)
    }

    fun startForegroundWithNotification(config: ServerConfig) {
        val notification = buildNotification(config, connectingLabel())
        startForegroundCompat(notification)
    }

    /**
     * 前台服务类型按版本收敛 (minSdk 33 起必须):
     * - API 34+ (`UPSIDE_DOWN_CAKE`): `specialUse` 是**显式**类型, 与 manifest 的
     *   `android:foregroundServiceType="specialUse"` + `FOREGROUND_SERVICE_SPECIAL_USE` 权限配套;
     * - API 29..33: 没有 `specialUse` 这个取值。不显式给 type 时系统会去解析 manifest 里的
     *   未知位 (0x40000000), 在 13 上属于未定义行为; 显式传 0 (`TYPE_NONE`) 是旧平台上的
     *   "无类型前台服务", 完全合法, 也避开 "type 不在 manifest 声明集合内" 的校验。
     *
     * 走 [ServiceCompat] 而不是直接 `startForeground`, 由 androidx 处理 34 的分支差异。
     */
    private fun startForegroundCompat(notification: Notification) {
        val type =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
        ServiceCompat.startForeground(service, NOTIFICATION_ID, notification, type)
    }

    /**
     * 通知栏文案一律经 [StatusDisplay] (与状态卡同源): 这里曾各写各的 `status_connecting`/
     * `status_verifying`/`status_connected`, 连接阶段一变 (LOAD/TUN/TUNNEL/DNS/ROUTES)
     * 通知栏就停在"正在连接"与状态卡对不上。[connectingLabel] 只用于**尚无任何状态**的
     * 前台启动瞬间 (此时没有 state 可渲染), 语义 = StatusDisplay 的 Connecting 分支。
     */
    private fun connectingLabel(): String =
        StatusDisplay.build(
            VpnState(status = VpnState.VpnStatus.Connecting),
            service::getString,
        )

    fun updateNotification(
        config: ServerConfig,
        status: String,
    ) {
        val notification = buildNotification(config, status)
        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    /** 状态变化 → 通知栏文案跟随 (连接阶段 / 已连接 / 网络验证中 / 连接异常 · <步骤>)。 */
    fun updateHealthNotification(state: VpnState) {
        // 门基于状态而非 isVpnRunning: TUN 阶段 (reportConnectStage) 发生在 isRunning=true 之前
        if (state.status == VpnState.VpnStatus.Disconnected ||
            state.status == VpnState.VpnStatus.Failed ||
            state.status == VpnState.VpnStatus.Disconnecting
        ) {
            return
        }
        val config = currentConfig() ?: return
        val label = StatusDisplay.build(state, service::getString)
        updateNotification(config, label)
    }

    /** 断开路径: 取消常驻通知 (前台由 Service.stopForeground 负责)。 */
    fun cancelNotification() {
        notificationManager?.cancel(NOTIFICATION_ID)
    }

    private fun buildNotification(
        config: ServerConfig,
        status: String,
    ): Notification {
        val intent =
            Intent(service, cn.srv0.sshinjector.ui.MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        val pendingIntent =
            PendingIntent.getActivity(
                service,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE,
            )

        val disconnectIntent =
            Intent(service, SshVpnService::class.java).apply {
                action = SshVpnService.ACTION_DISCONNECT
            }
        val disconnectPendingIntent =
            PendingIntent.getService(
                service,
                1,
                disconnectIntent,
                PendingIntent.FLAG_IMMUTABLE,
            )

        return Notification
            .Builder(service, CHANNEL_ID)
            .setContentTitle("SSHInjector")
            .setContentText("${config.name} - $status")
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentIntent(pendingIntent)
            // 锁屏隐藏内容: 服务器名/状态属用户配置信息, 不在公共预览里展示
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                Notification.Action
                    .Builder(
                        null,
                        service.getString(R.string.notification_action_disconnect),
                        disconnectPendingIntent,
                    ).build(),
            ).setOngoing(true)
            .build()
    }

    private companion object {
        private const val CHANNEL_ID = "vpn_service_channel"
        private const val NOTIFICATION_ID = 1
    }
}
