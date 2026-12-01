# SSHInjector

<div align="center">

**🌐 语言 / Languages：** [中文](README.md) · [English](README.en.md) · [Русский](README.ru.md)

</div>

<p align="center">
  <img src="docs/images/icon.png" width="120" height="120" alt="SSHInjector">
</p>

<div align="center">
  <img src="https://img.shields.io/badge/Android-13%2B-green.svg?style=flat-square&logo=android" alt="Android 13+">
  <img src="https://img.shields.io/badge/version-1.3.6-blue.svg?style=flat-square" alt="v1.3.6">
  <img src="https://img.shields.io/badge/License-MIT-yellow.svg?style=flat-square" alt="MIT License">
</div>

<div align="center">
  <h3>🔐 把手机流量安全地送到你自己的服务器</h3>
  <p>Android 13+ · 不需要 root · 只让选定的应用走 SSH 隧道</p>
</div>

---

## 👋 第一次用？从这里开始

> 完整 5 分钟图文步骤见 **[docs/QUICKSTART.md](docs/QUICKSTART.md)**。

1. **下载安装**：到 [Releases](https://github.com/tongtf/sshinjector/releases) 下载
   `sshinjector-1.3.6-arm64-v8a-release.apk`（绝大多数手机；32 位设备选 `armeabi-v7a`）。
2. **添加服务器**：设置 → 服务器管理 → 右上角「+」→「一键服务器配置」。
   填服务器 IP、SSH 端口、root/sudo 账号；应用会自动生成密钥并完成服务端加固。
3. **选应用（可选）**：设置 → 白名单，勾选需要走隧道的应用。
4. **连接**：首页点「连接」，允许 VPN 权限。状态显示 **已连接** 即真正可用
   （不只是“隧道建立了”）。

> 首页的「+」是**手动添加**；一键配置在服务器列表页右上角「+」。

---

## ✅ 它适合谁

- 想把自己的手机流量经**自己的 VPS** 出口，避免公共代理；
- 只需要 **TCP** 代理（网页、App 的 HTTP/HTTPS、SSH 等）；
- 希望按应用/域名拆分流量，或把不同流量分到多台服务器；
- 需要查看域名连接/流量统计，并据此维护广告/代理名单。

## ⚠️ 它不适合谁

- **需要 UDP 中继**（QUIC、HTTP/3、游戏联机）：本应用只做 TCP SOCKS5，非 DNS UDP 会被丢弃；
- 没有可 SSH 登录的服务器，或服务器不允许 TCP 转发（`AllowTcpForwarding`）；
- 期望“一键翻墙”、不需要自己服务器的纯客户端用户。

---

## ✨ 主要功能

| 功能 | 对用户意味着什么 |
|---|---|
| **一键服务端配置** | 填服务器信息即可自动建专用账号、部署公钥、加固 sshd（支持 OpenSSH / dropbear / OpenWrt） |
| **只代理选定应用** | 白名单模式，其他应用直连；名单为空自动退化为直连，避免断网 |
| **双栈 + 远端 DNS** | IPv4/IPv6 都可用；域名留到服务器解析，减少 DNS 泄露 |
| **多出口分流** | 按应用/域名/IP/端口把连接分到最多 5 台服务器（主出口 + 4 个附加） |
| **域名访问统计** | 看每个域名连接数/流量/应用归属；建议复核后才改名单，可撤销 |
| **资源档位** | LITE/DAY/BULK 控制连接数与内存；可给单个应用设上限 |
| **健康检测** | 每 15s 检查“是否真的能上网”，失败给出具体步骤，不只是一句“已连接” |
| **无 adb 排障** | 应用内日志可导出到 `Download/`，含数据面快照与故障归因 |
| **开机自启** | 记住上次服务器，开机自动恢复（受系统后台限制影响） |

---

## 🔍 它是怎么工作的（一句话版）

```
手机应用 → 系统 VPN（TUN）→ 应用内 SOCKS5 → SSH 隧道 → 你的服务器 → 互联网
```

- 手机**不需要 root**，使用 Android 官方 `VpnService`；
- 私钥保存在 Android Keystore，可开启指纹/面容保护；
- 服务器账号默认 `sshproxy`，无登录 shell、仅公钥、chroot 隔离（OpenSSH）。

技术架构与数据流见 [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) 或 Wiki 的
[Diagrams](https://github.com/tongtf/sshinjector/wiki/Diagrams)。

---

## ❓ 常见问题

**Q：手机需要 root 吗？**  
A：不需要。只有「一键服务器配置」需要**服务器上**的 root/sudo。

**Q：支持 HTTP/3 / QUIC / 游戏吗？**  
A：不支持 UDP 中继。DNS 会被处理，其余 UDP 丢弃并计数；QUIC 应用会自行重试退避。

**Q：为什么状态显示“已连接”但网页打不开？**  
A：看是否显示「连接异常 · <步骤>」。探测失败只降级显示，不会自动断开；按步骤归因排查。

**Q：Play 下载卡“等待中”，但浏览正常？**  
A：可能是服务器到 Google Play CDN 的 IPv4 段不通，且 `/etc/gai.conf` 强制 IPv4 优先。
见 [故障排查](docs/USER_GUIDE.md#8-故障排查)。

**Q：怎么安装？覆盖安装失败？**  
A：从 Releases 下载对应 ABI 的 APK。若旧版来自其他签名（例如不同电脑构建的 debug 包），
先卸载旧版再装。

**Q：统计会保存吗？会上传吗？**  
A：域名统计只在本次会话内存中，不落盘、不上传；只有你手动“应用建议”才会写本地名单。

更多见 **[docs/USER_GUIDE.md](docs/USER_GUIDE.md)** 或 Wiki
[FAQ](https://github.com/tongtf/sshinjector/wiki/FAQ)。

---

## 🆘 遇到问题

1. 看首页/通知栏的步骤归因；
2. 设置 → 日志 → 导出到 `Download/`（建议打开 DEBUG）；
3. 到 [GitHub Issues](https://github.com/tongtf/sshinjector/issues) 搜索或新开 issue，
   附上状态步骤、数据面快照、故障归因。

---

## 🔒 安全说明

- 生成的私钥保存在 Android Keystore，不可导出；导入的私钥以 AES-256-GCM 加密存储（解密仅在内存中）。
- 首次连接 TOFU 校验主机指纹；指纹变化会拒绝连接（防中间人）。
- 服务器端默认最小权限：专用账号、无 shell、仅公钥、chroot（OpenSSH）。
- 详细威胁模型与实现见 [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md)。

---

## 🛠 开发者

构建、架构、测试、发布流程已移到 **[docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md)**；
最终事实源是 **[AGENTS.md](AGENTS.md)**。

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

- 测试：806 个 JVM 单测；覆盖率 ratchet、夜间真机、变异冒烟（见
  [docs/specs/2026-11-30-test-coverage-plan.md](docs/specs/2026-11-30-test-coverage-plan.md)）。
- Wiki：[开发指南](https://github.com/tongtf/sshinjector/wiki/Developer-Guide) ·
  [测试](https://github.com/tongtf/sshinjector/wiki/Testing) ·
  [图集](https://github.com/tongtf/sshinjector/wiki/Diagrams)。

---

## 📚 文档导航

| 文档 | 内容 |
|---|---|
| [docs/QUICKSTART.md](docs/QUICKSTART.md) | 5 分钟上手 |
| [docs/USER_GUIDE.md](docs/USER_GUIDE.md) | 完整使用手册（含故障排查/FAQ） |
| [docs/server-setup.md](docs/server-setup.md) | 服务端手动配置、幂等、回滚 |
| [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) | 构建、架构、测试、发布 |
| [Wiki](https://github.com/tongtf/sshinjector/wiki) | 多出口/统计/资源档位/排障/图集 |

---

## 📄 许可证

MIT License · Copyright (c) 2024 SSHInjector Contributors

## 🙏 致谢

[mwiede/jsch](https://github.com/mwiede/jsch) · [dnsjava](https://github.com/dnsjava/dnsjava) ·
[Android VPN Toy](https://github.com/android/networking-samples) ·
[SocksDroid](https://github.com/6b6b6b/socksdroid)

---

<div align="center">
  <sub>Built with ❤️ for Android 13+ | <a href="https://github.com/tongtf/sshinjector">GitHub</a> | <a href="https://github.com/tongtf/sshinjector/issues">Issues</a></sub>
</div>
