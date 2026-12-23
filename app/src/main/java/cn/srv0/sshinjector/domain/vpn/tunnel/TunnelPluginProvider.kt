package cn.srv0.sshinjector.domain.vpn.tunnel

/**
 * 隧道插件工厂的领域端口: 按协议创建一个出口的 [TunnelPlugin] 实例。
 *
 * 实现留在 data 层 (`data/remote/tunnel`), 由 Hilt 按协议名注册进 map 注入 [TunnelManager]。
 * 这里只声明 [TunnelManager] 实际用到的成员 —— 工厂的具体依赖装配 (SSH 池 / SOCKS 代理 / …)
 * 是数据层细节, 领域层不该看见 (B2 分层收敛)。
 */
interface TunnelPluginProvider {
    /**
     * @param exitId 出口身份 (`"default"` / 用户命名), 见 [TunnelPlugin.exitId]
     * @param label  展示名 (只进日志前缀); 主出口传空串
     */
    fun create(
        exitId: String,
        label: String,
    ): TunnelPlugin
}
