# SSHInjector

<div align="center">

**🌐 Languages:** [中文](README.md) · [English](README.en.md) · [Русский](README.ru.md)

</div>

<p align="center">
  <img src="docs/images/icon.png" width="120" height="120" alt="SSHInjector">
</p>

<div align="center">
  <img src="https://img.shields.io/badge/Android-13%2B-green.svg?style=flat-square&logo=android" alt="Android 13+">
  <img src="https://img.shields.io/badge/version-1.3.5-blue.svg?style=flat-square" alt="v1.3.5">
  <img src="https://img.shields.io/badge/License-MIT-yellow.svg?style=flat-square" alt="MIT License">
</div>

<div align="center">
  <h3>🔐 Route your phone traffic through your own server</h3>
  <p>Android 13+ · no root · tunnel only the apps you choose, over SSH</p>
</div>

---

## 👋 First time? Start here

> Step-by-step guide: **[docs/QUICKSTART.en.md](docs/QUICKSTART.en.md)**.

1. **Install**: download `sshinjector-1.3.5-arm64-v8a-release.apk` from
   [Releases](https://github.com/tongtf/sshinjector/releases) (use `armeabi-v7a` on 32-bit devices).
2. **Add a server**: Settings → Server management → “+” → **One-click server setup**.
   Enter host/SSH port and a root/sudo account; the app generates a key and hardens the server.
3. **Pick apps (optional)**: Settings → Whitelist and select the apps to tunnel.
4. **Connect**: tap Connect on Home and allow VPN. Wait for **Connected** — that means the
   end-to-end probe passed, not merely that a tunnel was created.

> The “+” on Home is **manual add**; the wizard lives in the server list screen.

---

## ✅ Who it is for

- You want your phone traffic to exit through **your own VPS**, not a public proxy.
- You need **TCP** proxying (HTTP/HTTPS, SSH, most apps).
- You want per-app / per-domain routing, or to split traffic across multiple servers.
- You want to see per-domain connection/traffic stats and curate block/proxy lists.

## ⚠️ Who it is not for

- **UDP relay** (QUIC, HTTP/3, games): this is TCP-only SOCKS5; non-DNS UDP is dropped.
- Users without an SSH-accessible server (or with `AllowTcpForwarding` disabled).
- People looking for a ready-made “no server needed” VPN.

---

## ✨ Features

| Feature | What it gives you |
|---|---|
| **One-click server setup** | Creates a dedicated tunnel account, deploys the key, hardens sshd (OpenSSH / dropbear / OpenWrt) |
| **Per-app tunnel** | Whitelist mode; other apps go direct. Empty list falls back to direct to avoid black-holing |
| **Dual stack + remote DNS** | IPv4/IPv6; domains resolved on the server, less DNS leakage |
| **Multi-exit routing** | Route by app/domain/IP/port across up to 5 servers (primary + 4 exits) |
| **Domain statistics** | Per-domain connections/traffic/app; suggestions applied only after review, undoable |
| **Resource profiles** | LITE/DAY/BULK caps for connections/memory; per-app limits |
| **Health checks** | Every 15s end-to-end probe with step-level attribution, not just “connected” |
| **Log export** | Export logs to `Download/` with data-plane snapshots and failure summary |
| **Boot auto-connect** | Remembers the last server and restores on boot (subject to OS background limits) |

---

## 🔍 How it works (one line)

```
Apps → Android VPN (TUN) → in-app SOCKS5 → SSH tunnel → your server → Internet
```

- No root on the phone; uses the official `VpnService` API.
- Private keys stay in Android Keystore (optional biometric protection).
- Server account is `sshproxy`, no login shell, key-only, chroot (OpenSSH).

See [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) or the Wiki
[Diagrams](https://github.com/tongtf/sshinjector/wiki/Diagrams) for internals.

---

## ❓ FAQ

**Do I need root on the phone?**  
No. Only the **server** needs root/sudo for the one-click wizard.

**Does it support HTTP/3 / QUIC / games?**  
No UDP relay. DNS is handled; other UDP is dropped and counted. QUIC apps retry on their own.

**It says “Connected” but pages don’t load?**  
Look for **Connection issue · <step>**. Probe failures only degrade the status; they don’t
disconnect. Follow the step.

**Play Store downloads hang while browsing works?**  
Likely the server’s IPv4 path to the Play CDN plus `/etc/gai.conf` forcing IPv4. See
[docs/USER_GUIDE.md §8](docs/USER_GUIDE.md#8-故障排查) (Chinese).

**Is statistics data stored or uploaded?**  
No. Domain stats live in memory for the session; only applying a suggestion writes a local list.

---

## 🆘 Troubleshooting

1. Check the step shown on Home / in the notification.
2. Settings → Logs → export to `Download/` (enable DEBUG).
3. Search/open an issue at [GitHub Issues](https://github.com/tongtf/sshinjector/issues) with the
   status step, data-plane snapshot and failure summary.

---

## 🔒 Security

- Generated private keys stay in Android Keystore and cannot be exported; imported keys are AES-256-GCM encrypted at rest.
- TOFU host-key verification; a changed fingerprint is rejected.
- Least-privilege server account: no shell, key-only, chroot (OpenSSH).

---

## 🛠 Developers

Build/architecture/testing/release: **[docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md)**.
Source of truth: **[AGENTS.md](AGENTS.md)**.

```bash
export JAVA_HOME=/path/to/jdk-17
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

- 806 JVM tests; coverage ratchet, nightly instrumented tests, mutation smoke
  (`docs/specs/2026-11-30-test-coverage-plan.md`).
- Wiki: [Developer Guide](https://github.com/tongtf/sshinjector/wiki/Developer-Guide) ·
  [Testing](https://github.com/tongtf/sshinjector/wiki/Testing).

---

## 📚 Docs

| Doc | Content |
|---|---|
| [docs/QUICKSTART.en.md](docs/QUICKSTART.en.md) | 5-minute quick start |
| [docs/USER_GUIDE.md](docs/USER_GUIDE.md) | Full manual (Chinese) |
| [docs/server-setup.md](docs/server-setup.md) | Manual server setup, idempotency, rollback |
| [docs/DEVELOPER_GUIDE.md](docs/DEVELOPER_GUIDE.md) | Build, architecture, tests, release |
| [Wiki](https://github.com/tongtf/sshinjector/wiki) | Multi-exit, stats, profiles, troubleshooting |

---

## 📄 License

MIT License · Copyright (c) 2024 SSHInjector Contributors

## 🙏 Credits

[mwiede/jsch](https://github.com/mwiede/jsch) · [dnsjava](https://github.com/dnsjava/dnsjava) ·
[Android VPN Toy](https://github.com/android/networking-samples) ·
[SocksDroid](https://github.com/6b6b6b/socksdroid)

---

<div align="center">
  <sub>Built with ❤️ for Android 13+ | <a href="https://github.com/tongtf/sshinjector">GitHub</a> | <a href="https://github.com/tongtf/sshinjector/issues">Issues</a></sub>
</div>
