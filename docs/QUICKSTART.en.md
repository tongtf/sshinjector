# 5-minute quick start

> First time with SSHInjector? Start here. Full manual: [USER_GUIDE.md](USER_GUIDE.md) (Chinese).
> Server-side commands: [server-setup.md](server-setup.md).

## 0. What you need

| Item | Requirement |
|---|---|
| Phone | Android 13 (API 33) or newer. **No root on the phone** |
| Server | A Linux VPS or OpenWrt box reachable over SSH (OpenSSH or dropbear) |
| Server access | **root or sudo** for the one-click wizard (manual mode works without it) |
| Network | The phone must reach the server's SSH port (default 22) |

> This app proxies **TCP only**. DNS (UDP:53) is intercepted; other UDP (QUIC/games) is dropped
> and counted. That is expected.

## 1. Install

1. Open [GitHub Releases](https://github.com/tongtf/sshinjector/releases) and download:
   - most phones: `sshinjector-<version>-arm64-v8a-release.apk`
   - older 32-bit devices: `...-armeabi-v7a-release.apk`
2. Allow installation from your file manager if prompted.
3. If an older build signed with a different key is installed, uninstall it first.

## 2. Add a server (one-click recommended)

Path: **Settings → Server management → “+” (top right) → One-click server setup**.

> The “+” on the Home screen is **manual add**, not the wizard.

Four steps:

1. **Server**: name, host (IP/domain), SSH port (default 22).
2. **Login**: a user with root/sudo on the server. Credentials are used for this setup only and
   are **not stored**.
3. **Setup**: the app generates a key, uploads the script/public key, runs it, and verifies.
4. **Done**: save. The login user becomes `sshproxy`, and the key points to the generated
   ECDSA P-256 key.

No root/sudo? The wizard reports “local config only”; the server is saved but you must deploy
the public key manually (see [server-setup.md](server-setup.md)).

## 3. Whitelist (optional)

**Settings → Whitelist**: search and select apps that should go through the tunnel.

- Without a whitelist, all app traffic goes through the tunnel.
- In whitelist mode only selected apps are tunneled; an empty list falls back to direct
  connections to avoid black-holing fake-IP traffic.
- Changes take effect without reconnecting.

## 4. Connect and verify

1. Tap **Connect** on Home and allow the VPN permission.
2. Wait for **Connected**. “Verifying network” means the first probe is still running.
3. **Connection issue · <step>** / **Connect failed · <step>** tells you which layer failed:
   SSH / auth / local proxy / tunnel channel / DNS / remote network / TUN.

## 5. Optional features

| Feature | Path | One-liner |
|---|---|---|
| Multi-exit routing | Settings → Multi-exit | Route by app/domain/IP across up to 5 servers |
| Domain stats | Settings → Domain statistics | Connections/traffic per domain; apply suggestions only after review |
| Resource profiles | Settings → Resources & usage | LITE/DAY/BULK caps; per-app limits |
| Log export | Settings → Logs | Copy/export to `Download/`; main evidence without adb |

## 6. First-run troubleshooting

**Cannot connect / SSH timeout**
- Verify `ssh user@host -p port` from another device;
- Ensure `AllowTcpForwarding yes` on OpenSSH (default);
- Repeated connect/disconnect can accumulate server-side sessions; wait or switch networks.

**Connected but no browsing**
- Check the status step (DNS / remote network / tunnel channel);
- Confirm the server itself can reach the target; compare several sites.

**Some app/CDN stalls while browsing works**
- Possibly the server's IPv4 path to that CDN is broken (e.g. Google Play downloads).
  See the Troubleshooting page on the Wiki.

**QUIC / HTTP3 / games fail**
- Expected: TCP-only proxy, no UDP relay.

## 7. Getting help

1. Settings → Logs → export to `Download/` (enable DEBUG first);
2. Include the status step, time, data-plane snapshot and failure summary;
3. Search/open an issue at [GitHub Issues](https://github.com/tongtf/sshinjector/issues).

> More: [USER_GUIDE.md](USER_GUIDE.md) · [server-setup.md](server-setup.md) ·
> [Wiki](https://github.com/tongtf/sshinjector/wiki).
