# SSHInjector Threat Model (2026-12-23)

> Security/performance wave, stream 24. Baseline: the 2026-12-23 working tree (the version that
> passed the five Gradle gates). **Read-only review**: no Gradle, no device, no test execution.
> Every claim below cites a source location or a documented project fact; anything I could not
> verify is listed in §8 instead of being asserted.
>
> Related documents: `2026-12-23-host-key-trust-plan.md` (host-key trust design, stream 1),
> `2026-12-23-security-performance-wave-plan.md` (stream ownership),
> `2026-12-23-deferred-findings-triage.md`, `docs/specs/2026-10-18-device-verification-checklist.md`
> (the only real-device regression matrix).
>
> Path convention: source paths are relative to `app/src/main/java/cn/srv0/sshinjector/` unless
> they start with `app/`, `docs/`, `scripts/` or `gradle/`. Android/config files keep their full
> repo-relative path.

## 0. Priority and status convention

| Level | Meaning for this project |
|---|---|
| **P0** | Blocks a security-relevant release; fix before shipping. |
| **P1** | Next batch. Real exposure with a plausible attacker; needs a design or a code change. |
| **P2** | Opportunistic. Defense-in-depth, or requires root/device compromise/rare preconditions. |
| **P3** | Accepted and documented. Revisit only when its precondition changes. |

Status words: **Mitigated** = a control exists and covers the path; **Partial** = a control exists
but a bypass or condition remains; **Accepted** = no practical fix in the current scope;
**Out of scope** = covered by §6.

## 1. The system in one paragraph

SSHInjector is an Android 13+ (`minSdk 33`) `VpnService` that carries the device's TCP traffic
through a user-owned SSH server. UDP is degraded: non-DNS UDP is dropped, DNS is intercepted
(`UdpRelay`). The VPN stack terminates TCP locally and forwards it to a loopback SOCKS5 proxy,
which opens a JSch `ChannelDirectTCPIP` on the SSH session. The return path is written straight to
the TUN by a single writer. Configuration lives in Room and DataStore; credentials are encrypted
with Android Keystore keys; host-key trust lives in Room **and** an app-private file.

```
apps → TUN (VpnService) → PacketProcessor → TcpStateMachine
     → 127.0.0.1:<socksPort>  SOCKS5 + RFC1929 auth (per-session random token)
     → JSch ChannelDirectTCPIP → SSH server → target host
DNS:  DnsInterceptor (fake IP in REMOTE/WHITELIST; protected socket in SYSTEM/SPLIT-miss)
back: SSH → Socks5Relay → TunSink (single writer) → TUN
```

## 2. Assets

| ID | Asset | Where it lives | Why it matters | Protection at rest |
|---|---|---|---|---|
| A1 | Server passwords | `servers.password` (Room) | Authenticates to the user's SSH server; passwords are often reused | AES-GCM with Android Keystore key `ssh_credential_aes` (`data/remote/ssh/CredentialCrypto.kt:25-52`); ciphertext format `enc:v1:` (`AesGcmCipher.kt:17-44`) |
| A2 | SSH private keys | AndroidKeyStore aliases `ssh_key_*`; `filesDir/imported_keys`, `filesDir/generated_keys` | Full shell on the server | Non-exportable Keystore keys (`SshKeyManager.kt:112-134`), optional per-key biometric (`:93-98`, `:126-131`); imported/software keys AES-GCM wrapped by Keystore key `ssh_import_wrapper_aes` (`:333-346`, `:370-...`) |
| A3 | Host-key trust records | `servers.hostKeyFingerprint`; `filesDir/known_hosts`; `filesDir/known_hosts_types` | The only defense against a MITM on the SSH hop | App sandbox; DB + file cross-check (`JschKnownHosts.kt:127-135`, `:338-379`) |
| A4 | Tunneled traffic | Process memory; SSH transport | Confidentiality/integrity of everything the user sends | SSH AEAD (aes-gcm whitelist, `JschSessionAlgorithms.kt:143-150`) |
| A5 | Visited domains | `DomainStatsStore` (memory), DNS maps, app log lines | Full browsing profile | Memory only; log export redaction (`LogRedaction.kt:36-53`) |
| A6 | App usage and limits | `app_usage_daily`, `app_limits` (Room) | Which apps used the network, when, how much | App sandbox only |
| A7 | Routing/exit config, ad-block and domain lists | DataStore `settings`, `proxy_exits`, `multi_exit_rules` | Redirects traffic; can be abused to bypass policy | App sandbox only |
| A8 | Logs and exports | `AppLogHub` memory; clipboard; `Download/` | Hostnames, `host:port`, fingerprints, error details | In memory; redaction on export (default on) |
| A9 | Release signing key and CI secrets | `keystore/release.jks`, `keystore.properties`, GitHub secrets | Can sign a malicious update the device would trust | Gitignored files; CI secret restore; release fails closed |
| A10 | VPN interface and SOCKS token | TUN fd; `Socks5TunnelPlugin._socksAuth` | Redirects all traffic; the token is the only gate on the loopback proxy | Per-session `SecureRandom` token (`Socks5TunnelPlugin.kt:164-175`) |

## 3. Trust boundaries and entry points

| Boundary / entry point | Who can cross it | What they can do | Control |
|---|---|---|---|
| Compose UI (`MainActivity`) | Any same-device app can launch it (`exported=true`, no permission) | Drive user-facing actions; no mutating intent extras are read | `app/src/main/AndroidManifest.xml:52-62`; `ui/MainActivity.kt:79-87` (`FLAG_SECURE` `:83`) |
| `VpnService` (`SshVpnService`) | Only the system: `BIND_VPN_SERVICE` is signature-level | Start/stop the tunnel via `ACTION_CONNECT/DISCONNECT/REBUILD` | `AndroidManifest.xml:38-50`; `vpn/SshVpnService.kt:134-170` |
| `BootReceiver` | System broadcast `BOOT_COMPLETED` (protected broadcast) | Trigger auto-connect | `AndroidManifest.xml:68-75`; `vpn/BootReceiver.kt:23-60` |
| Local SOCKS5 | **Any app on the device** (loopback is shared, `Socks5ProxyServer.kt:281-283`) | Attempt proxy use; consume handshake resources | Bind `127.0.0.1` (`:131-144`), mandatory RFC1929 auth (`Socks5Handshake.kt:36-43`, constant-time compare `:72-89`), random 16-byte token per connect (`Socks5TunnelPlugin.kt:164-175`), connection cap |
| SSH remote server | Server operator or whoever compromises it | See plaintext inside the tunnel; inject/modify responses | Host-key pinning; algorithm whitelist |
| Room / DataStore | This app's process only (sandbox + file-based encryption) | Read/write all config | Android sandbox; no DB encryption (§5.10) |
| `Download/` exports and clipboard | User; other apps via SAF/Files; foreground apps can read clipboard | Read exported logs/CSV, copied text | Redaction default (`ui/screen/settings/LogViewModel.kt:111`); user action required |
| Build/CI supply chain | Maven mirrors, plugin authors, GitHub Actions tags, maintainer accounts | Inject code into the APK or sign it | Central version pins; `FAIL_ON_PROJECT_REPOS` (`settings.gradle.kts:11`); release signing fail-closed (`app/build.gradle.kts:174-192`); **no artifact verification** (§5.4) |
| Installed apps / uid visibility | This app | List all installed apps; attribute sockets to uids | `QUERY_ALL_PACKAGES` (`AndroidManifest.xml:21`); `ui/screen/whitelist/InstalledAppsSource.kt:55`; `ConnectivityAppUidResolver` |
| Server provisioning (wizard) | The SSH server being set up (still unpinned on first connect) | Receive the sudo password and tunnel public key | Script hash check + stdin-only secrets (`data/remote/config/ServerProvisioner.kt:29-31`); TOFU still applies (§5.1) |

## 4. Threats

| ID | Goal (STRIDE) | Attacker capability | Path | Existing mitigation | Residual risk | P |
|---|---|---|---|---|---|---|
| TM-01 | **S**poofing | On-path attacker (hostile Wi-Fi/router/DNS/BGP) or a wrong server; also the provisioning server | Terminate SSH with their own host key **before any pin exists**; steal password/public key, relay traffic | `StrictHostKeyChecking=yes` (`SshSessionPool.kt:221`); JSch aborts on non-OK; DB pin is authoritative (`JschKnownHosts.kt:349-353`); malformed record → CHANGED (`:362-371`); OpenSSH-formula fingerprint in the log (`:442-445`, `:503-506`); modern host-key order (`JschSessionAlgorithms.hostKeyAlgorithms`) | **Silent TOFU, not fixed**: `Absent` → `saveTofu()` → OK with no user confirmation (`JschKnownHosts.kt:428-432`, `saveTofu` `:474-494`); if the save fails it still returns OK. Trust policy/coordinator/dialog exist (`domain/vpn/HostKeyTrustDecision.kt`, `data/remote/ssh/HostKeyTrustCoordinator.kt`, `ui/component/HostKeyTrustDialog.kt`) but production wiring is pending (no `HostKeyTrustGate`/`pendingHostKeyTrust` in main source). The same happens for wizard/one-shot sessions (`RemoteCommandRunner.kt:100`), where the sudo password is sent over that first connection | **P0** |
| TM-02 | **S/T** | Crash, disk-full, cleanup tool, user "clear data", or a partial write | Corrupt/delete a trust record so the next connect re-trusts or bypasses | Malformed line is fail-closed (`JschKnownHosts.kt:362-371`); read errors propagate instead of looking "unknown" (`:305-312`); DB pin survives file deletion (`:349-353`); type sidecar keeps host-key algorithm stable | Atomic known_hosts write **landed 2026-12-23**: temp file in the same directory → fsync → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` with a plain-replace fallback and temp-file cleanup on failure (`JschKnownHosts.kt:41-78`, call sites `:227`, `:246`, `:324`, `:341`). Still open: if DB fingerprint is also absent (wizard-created row, one-shot exec) a deleted file or "clear data" means silent re-TOFU; DB/file conflict is only visible in the edit screen; v2 format + migration pending | **P1** |
| TM-03 | **I**nfo disclosure | Root, forensic/backup tool, or app-process compromise | Read `servers.password` from the DB file | Keystore AES-GCM (`CredentialCrypto.kt:25-52`); backups excluded (`AndroidManifest.xml:26`, `app/src/main/res/xml/backup_rules.xml:3-5`) | The Keystore key is not bound to user authentication, so a compromised unlocked OS can decrypt; legacy plaintext rows stay until the startup migration succeeds (`ServerRepositoryImpl.kt:157-166`); password lives as an immutable `String` in memory (`SshSessionPool.kt:203-210` zeroes only the byte copy) | P2 |
| TM-04 | **I** | Root, backup, or ADB-enabled extraction | Read the whole SQLite file | App sandbox + FBE; backup excluded | **No DB-level encryption** (`AppDatabase.kt:73-86`: no `openHelperFactory`/SQLCipher): host/port/username, routing rules, whitelist, host-key pins and per-app usage are plaintext in `sshinjector.db` | P2 |
| TM-05 | **I** | Root or app compromise | Steal key material | Non-exportable Keystore keys; optional per-key biometric; AES-GCM wrapper for imported/software keys (`SshKeyManager.kt:141-149`, `:333-346`) | The wrapper key requires no user auth; software Ed25519 keys are files; legacy passphrase column exists (`data/local/entity/Entities.kt:19`) | P2 |
| TM-06 | **I** | Cloud backup or device-transfer pipeline | Copy app data to another device/cloud | `allowBackup=false` (`AndroidManifest.xml:26`) plus full exclusions for cloud **and** device transfer (`app/src/main/res/xml/data_extraction_rules.xml:3-12`) | OEM migration tools that ignore the flags, or root | P3 |
| TM-07 | **E**levation / abuse | Any app on the same device | Connect to `127.0.0.1:1080` and try to use the tunnel as an open proxy, or exhaust handshake slots | Loopback bind, mandatory auth, constant-time compare, 128-bit random token per session, connection cap (`Socks5ProxyServer.kt:131-144`, `:281-283`; `Socks5Handshake.kt:36-89`) | Unauthenticated peers still consume a socket + selector + handshake timeout up to the cap; no source-uid allowlist; token only protects while the process holds it | P2 |
| TM-08 | **I** | Malicious/compromised SSH server operator | Read plaintext inside the tunnel; log destinations; alter content | Host-key pin detects a *change*, not a malicious first server; SSH crypto whitelist | By design: the server is trusted-but-external. HTTPS/TLS at the app layer would still terminate inside the server for plaintext targets | P2 (accepted) |
| TM-09 | **T**ampering | On-path attacker; malicious server offering weak algorithms | Force a weak KEX/cipher/host-key type | Explicit whitelists (`JschSessionAlgorithms.kt:143-150`), PQ KEX first, no CBC/SHA-1/chacha, `JschAlgorithmWhitelistTest` | ECDH fallback must stay for BC-unavailable/old servers; JSch/BouncyCastle implementation bugs are inherited | P2 |
| TM-10 | **I/T** | Local network/ISP; upstream resolver; local app sending forged DNS responses | Observe or poison DNS; pollute real-IP→domain mapping | Fake-IP isolation and separate `realIpToDomain`; QUESTION cross-check in `DnsSystemResolver.onDnsResponse`; per-session generation reset; VPN DNS excluded from upstream (`DnsSystemResolver.kt:125-129`, `DnsInterceptor.kt:363-366`) | SYSTEM/SPLIT-miss DNS is plaintext UDP by protocol; the upstream resolver sees queries; spoofing is only bounded by 16-bit ID + source port + question match | P2 |
| TM-11 | **T**ampering | Attacker between the VPS and the probe endpoint | Forge the health-probe response; learn probe timing | Only a status line is consumed; HTTPS exit-IP endpoints with hostname verification (`ConnectivityProber.kt:261-271`, `:388-393`); D3: probe only affects display, never kills/reconnects | Default endpoint is **`http://`** (`:380`); raw `Socket` bypasses the platform cleartext policy; HTTPS was rejected because the NCSI certificate SAN does not cover `www.msftconnecttest.com` (`:372-378`) | P3 |
| TM-12 | **I** | Whoever reads a copied/exported log; the user's own clipboard history; another app later | Exfiltrate domains, hosts, fingerprints from logs or CSV | Logs are memory-only; redaction is on by default and shared by copy + export (`LogViewModel.kt:111`, `:232-240`, `:246-273`; `LogScreen.kt:124-134`; `LogRedaction.kt:47-67`) | Now also masks URL userinfo (`scheme://user[:pass]@` → `***@`), IPv6 zone IDs (masked with the address) and `·[ ]host:port` with one optional space (`LogRedaction.kt:14-16`, `:23-25`, `:52-65`, `:81`, `:140`, `:160`, `:163`). Still heuristic: URL path/query, email local part, single-label hosts without a port or `·`, usernames and app names are not masked, TLD is kept via an allowlist (`:27-32`, `:89-107`); the user can switch it off; clipboard is not marked sensitive; the **domain-statistics CSV is exported unredacted** with domains, real IPs, uids and app names (`ui/screen/settings/DomainStatsActions.kt:147-180`, `domain/vpn/DomainStatsCsv.kt`) | **P1** |
| TM-13 | **I** (diagnostics) | Any log flood, slow subscriber, or process death | Drop the evidence needed to diagnose a failure | Failure counter + bounded WARNING/ERROR audit ring (`domain/obs/AppLogHub.kt:54-61`, `:63-93`, `:141-150`); counters surface in the 60 s snapshot | Ordinary lines are dropped when the buffer is full (`:131-133`); the audit ring is only WARNING/ERROR and can evict; process death loses everything; counters are only readable in the next snapshot | P2 |
| TM-14 | **E**levation (supply chain) | Mirror operator, network attacker, or malicious upstream artifact | Serve altered bytes for a pinned coordinate; compromise a Gradle plugin or a GitHub Action tag | Central version pins (`build.gradle.kts` plugins block); `FAIL_ON_PROJECT_REPOS` (`settings.gradle.kts:11`); repo-owned artifacts are not used | Tencent/Tsinghua mirrors come **before** google/Maven Central (`settings.gradle.kts:3-5`, `:13-16`); **no `gradle/verification-metadata.xml`** (`gradle/` contains only `wrapper/`); no dependency locking; Actions are pinned by mutable tags (`actions/checkout@v5` etc., `.github/workflows/ci.yml:30-50`); JitPack fallback (`settings.gradle.kts:17`) | **P1** |
| TM-15 | **E**levation | Thief of a build machine or of CI secrets | Sign a malicious update with the trusted key | Release now **fails closed** without unified signing (`app/build.gradle.kts:174-192`); CI refuses a release without secrets and asserts the signer fingerprint (`.github/workflows/ci.yml:331-343`, `:356-...`); `permissions: contents: read` by default (`:12-13`) | Keystore + `keystore.properties` sit in the repo root (gitignored) on every build machine; debug builds still use the machine-local debug key (`app/build.gradle.kts:120-124`, warning `:20-30`) and are not publishable | P2 |
| TM-16 | **I** | This app itself (or whoever compromises it) | Enumerate every installed package | Only local use for whitelist and per-app screens (`InstalledAppsSource.kt:55`); permission is declared with an explicit lint ignore (`AndroidManifest.xml:21`) | Broad visibility with no runtime narrowing; Play policy is a distribution concern (§6); inventory never leaves the device | P3 |
| TM-17 | **I** | Root/backup reader; CSV export recipient | Reconstruct per-app network behavior | uid attribution is display/quota only and never drives tunnel decisions (documented invariant); usage table is bounded and 90-day-retained (`AppUsageStore`) | `app_usage_daily` persists per-app usage unencrypted; CSV adds app names next to domains/IPs (`DomainStatsCsv.kt`) | P2 |
| TM-18 | **I/E** | Someone with the unlocked device | Open the app, read/export logs, connect with stored keys | Per-key biometric gate (`ui/biometric/GateAction.kt:21-25`, `ui/biometric/BiometricAuth.kt:34-45`); OS lock/FBE | **No app-launch lock**: `MainActivity` renders the UI directly; a key without biometric protection is usable immediately; exports are one tap away. `FLAG_SECURE` is now set on the activity window before `setContent` (`ui/MainActivity.kt:83`), so system screenshots/recording/recents thumbnails are blocked, but it is per-window (dialogs such as `HostKeyTrustDialog`, toasts and the notification shade may not inherit it; per-window PASS only from device checklist S53), it does not stop adb (debug builds) or root, does not stop photographing the screen with another device, and there is no user opt-out | **P1** |
| TM-19 | **T**ampering | Process death or DataStore write failure between delete and clear | Boot auto-connect targets a stale id | `ServerDeleter` clears in `finally` + `NonCancellable` (`domain/usecase/ServerDeleter.kt:71-78`); boot validates against existing rows (`vpn/LastServerBootstrap.kt:35-47`, `vpn/BootReceiver.kt:39-60`) | Id reuse: a stale id that now belongs to another server silently connects to the wrong one (documented in `LastServerBootstrap.kt:20-24`); a failed clear leaves the record for the next boot to heal | P3 |
| TM-20 | **D**enial of service | Same-device app; hostile remote target; packet flood | Exhaust loopback handshakes, SSH threads, or the TUN queue | SOCKS connection cap; `SshIoDispatcher.isSaturated()` rejects before a blocking connect; bounded `TunWriter` queue; connect timeouts (`TcpHandshake`, `Socks5TargetConnector`) | CPU/bandwidth flooding is not preventable in-process; a remote peer can still hold channels until the timeouts | P2 |
| TM-21 | **T**ampering | Local or upstream attacker forging a DNS reply | Poison the fake-IP/real-IP mapping and route a victim domain to an attacker IP | 16-bit random query ID (1..65535), source-port entropy, QUESTION name+type cross-check (`DnsSystemResolver.onDnsResponse`, see `2026-12-23-deferred-findings-triage.md` §1-2), per-session generation | Off-path spoofing needs ID + port + question; any app that can send DNS through the TUN can populate stats, but not another app's mapping | P2 |
| TM-22 | **E**levation (UI) | Same-device app drawing an overlay | Tapjack the user into connecting/deleting/exporting | No mutating intent extras; user interaction required (`AndroidManifest.xml:52-62`) | `filterTouchesWhenObscured` / `HIDE_OVERLAY_WINDOWS` are not used, so a malicious overlay can misdirect taps | P3 |
| TM-23 | **I/T** | Malicious system CA; compromised server of a downloaded list | Intercept ad-block/domain-list or exit-IP fetches | System-only trust anchors and cleartext disabled for the HTTP stacks (`app/src/main/res/xml/network_security_config.xml:3-8`); hostname verification on the prober's TLS (`ConnectivityProber.kt:261-271`) | No certificate pinning anywhere; a compromised system CA defeats all HTTPS fetches; user-installed CAs are (correctly) not trusted | P2 |
| TM-24 | **R**epudiation | Anyone later asking "what did the tunnel do?" | Destroy the evidence | Application log (in memory) + domain stats (in memory) | Nothing is persisted by design; after process death there is no forensic trail except exported files the user made | P3 |
| TM-25 | **I**nfo disclosure | Another app with `MediaProjection`, a thief, or the recents screen | Screenshot the server list, log page, or domain statistics | `FLAG_SECURE` on the activity window set before `setContent` (`ui/MainActivity.kt:83`, in `onCreate` `:79-87`): system screenshots/recording are blocked and the recents thumbnail is blanked | Per-window only: Compose dialogs (e.g. `HostKeyTrustDialog`), toasts and the notification shade are separate windows and may not inherit it (per-window PASS only from device checklist S53); adb on debug builds and root still read app data; another device can photograph the screen; no user opt-out | P3 |
| TM-26 | **E**levation | Thief of the device or of a key/password | Reuse stored credentials to log into the server outside the app | Per-key biometric; Keystore non-exportability; `PreferredAuthentications=publickey,password` (`SshSessionPool.kt:225-227`) | Password auth stays available whenever a password is stored; there is no device binding or rate limit on the server side | P2 |
| TM-27 | **T/D**enial | Whoever controls a configured list URL (or its TLS path) | Serve huge or pathological ad-block/domain rules that slow connect or alter routing exemptions | 20 MB download cap and timeouts (`data/local/RemoteListFetcher.kt:8-12`, `:39-55`); HTTPS defaults (`SettingsDataStore.kt:85`, `:93-95`); checksum sibling file for corruption | Parsing/compiling attacker-supplied rules is unbounded by content complexity (only bytes are capped); a malicious list can add `@@` exemptions or bogus domains; the fetch helper itself accepts `http` (`RemoteListFetcher.kt:32-35`), which the cleartext policy then rejects at runtime | P2 |

**Top risks:** TM-01 (silent first trust, amplified by provisioning sending a sudo password over that first session) is the only P0. The P1 cluster is TM-02 (trust record durability), TM-12 (exports), TM-14 (build supply chain) and TM-18 (unlocked-device access).

### 4.1 Three scenarios worth walking end to end

**A. Hostile network during first setup (TM-01 → TM-26).** A user on hotel Wi-Fi adds a server with the wizard. Nothing is pinned yet, so an on-path attacker terminates SSH with their own host key. The wizard sends the login/sudo password over that session via stdin (`data/remote/config/ServerProvisioner.kt:29-31`, `data/remote/ssh/RemoteCommandRunner.kt:126-127`), so the attacker learns a reusable server credential, and the trusted pin saved afterwards belongs to the attacker. The only later signal is the `CHANGED` error if the attacker ever stops relaying. Impact is credential theft, not just traffic interception.

**B. Stolen, unlocked phone (TM-18 → TM-12, TM-26).** The app has no launch lock, so the thief opens it directly (`ui/MainActivity.kt:79-87`). Logs can be copied/exported (redacted by default, but the switch is in the UI) and the domain CSV is unredacted. If the stored key was not created with `requireBiometric`, connecting needs no user verification; the biometric gate only protects keys explicitly marked for it (`ui/biometric/GateAction.kt:21-25`).

**C. Compromised build input (TM-14 → TM-15).** A mirror listed before the canonical repository serves altered bytes for a pinned dependency (no verification metadata), or a mutable Action tag is repointed. The resulting build runs with the release keystore available on the machine/CI, so the attacker can exfiltrate secrets or produce a correctly signed malicious APK. The fail-closed signing check prevents unsigned releases, not a compromised signer.

### 4.2 Security invariants that must not regress

These are the load-bearing properties behind the table; a change that breaks one reopens the corresponding threat even if the code still compiles.

| # | Invariant | Evidence |
|---|---|---|
| I-1 | Every TCP establishment path uses the single `markEstablished` entry; fake-IP acquire/release are paired under the connection monitor | Documented in AGENTS.md; `TcpEstablishedGuardTest` |
| I-2 | `appUid` never drives tunnel/routing decisions; it only feeds display and per-app quotas | AGENTS.md domain-stats section; `ConnectivityAppUidResolver` |
| I-3 | A host-key mismatch or a malformed trust record is `CHANGED`, never auto-retrusted | `JschKnownHosts.kt:349-371` |
| I-4 | Release artifacts fail closed without unified signing | `app/build.gradle.kts:174-192` |
| I-5 | Backups/device transfer are fully excluded; passwords are never written in plaintext | `AndroidManifest.xml:26`, `backup_rules.xml:3-5`, `data_extraction_rules.xml:3-12`, `AesGcmCipher.kt:17-28` |
| I-6 | The loopback SOCKS server requires RFC1929 auth and compares it in constant time | `Socks5Handshake.kt:36-43`, `:72-89` |
| I-7 | Export redaction is on by default and the in-app list stays raw | `LogViewModel.kt:111`; `LogRedaction.kt:6-8` |
| I-8 | Server deletion clears `last_server_id` in `finally` + `NonCancellable`, and boot validates it against existing rows | `ServerDeleter.kt:71-78`; `vpn/LastServerBootstrap.kt:35-47` |
| I-9 | Real-IP and fake-IP mappings stay in separate tables, so real-IP load cannot evict fake-IP pins | `DnsInterceptorTest.real ip mappings must not evict fake ip mappings` |

## 5. Verified residuals

Status of each item named in the wave brief (1–11), plus three residuals found during this review (12–14):

1. **First-connect TOFU** — **open (P0)**. `KnownHostsHostKeyRepository.check()` still calls `saveTofu()` on `StoredFingerprint.Absent` and returns `OK` (`JschKnownHosts.kt:428-432`, `saveTofu` `:474-494`). Design and gating plan exist in `2026-12-23-host-key-trust-plan.md`; no gate is implemented yet.
2. **Plaintext default probe** — **open (P3)**. `ConnectivityProber.DEFAULT_ENDPOINT = "http://www.msftconnecttest.com/connecttest.txt"` (`ConnectivityProber.kt:380`), deliberately, because the NCSI certificate does not cover that hostname (`:372-378`). The probe only affects the health display (D3); the exit-IP endpoints are HTTPS with hostname verification (`:261-271`, `:388-393`).
3. **Unredacted logs/exports** — **partially mitigated (P1)**. `LogRedaction.kt` exists and copy/export share it; default is on (`LogViewModel.kt:111`, `LogScreen.kt:124-134`). Remaining: heuristic gaps (single-label hosts, usernames, app names, URL paths, TLD kept), a user-facing off switch, the unredacted domain-statistics CSV (`DomainStatsActions.kt:147-180`), and no clipboard "sensitive" flag (`LogViewModel.kt:232-240`).
4. **Third-party mirrors without dependency verification** — **open (P1)**. Mirrors precede canonical repositories (`settings.gradle.kts:3-5`, `:13-16`); `gradle/verification-metadata.xml` does not exist (`gradle/` has only `wrapper/`); no dependency locking; GitHub Actions use mutable tags.
5. **`QUERY_ALL_PACKAGES`** — **open by design (P3)**. Declared at `AndroidManifest.xml:21` for the whitelist and per-app screens; any narrowing must preserve `getInstalledApplications` behavior (`InstalledAppsSource.kt:55`).
6. **Release signing fallback** — **fixed on the release path (P2 residual)**. `gradle.taskGraph.whenReady` throws for release artifact tasks when unified signing is missing (`app/build.gradle.kts:174-192`), and CI asserts the signer fingerprint. The debug fallback to the machine-local debug key remains intentionally (`:120-124`); the shared keystore and its passwords are still a high-value secret (§4 TM-15).
7. **App-private known_hosts** — **partially mitigated; private format by design (P1 with TM-02)**. The file under `filesDir` is a private format (`host,port type base64(base64(blob)) fp`; documented at `JschKnownHosts.kt:165-176`, written by `saveHostKey` `:207-231`, parsed by `parseFingerprintToken` `:149-163`) that cannot be read or repaired with OpenSSH tools; it is protected only by the app sandbox. Writes are atomic since 2026-12-23: same-directory temp file → flush + fsync → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`, with a plain-replace fallback and temp-file cleanup on failure (`JschKnownHosts.kt:41-78`; call sites `:227`, `:246`, `:324`, `:341`); a crash or power loss can at worst fall back to the complete previous file, never a half-written one (`:36-37`). Remaining: v2 format + migration are still pending (`2026-12-23-host-key-trust-plan.md` §4, stream 6 owns the file).
8. **Dangling `last_server_id`** — **mitigated (P3 residual)**. Boot-side validation now clears stale/non-positive ids (`vpn/LastServerBootstrap.kt:35-47`, `vpn/BootReceiver.kt:39-60`), on top of `ServerDeleter`'s `finally` + `NonCancellable` clear (`ServerDeleter.kt:71-78`). Remaining: id reuse and a failed DataStore clear.
9. **Log loss** — **bounded, still possible (P2)**. Ordinary lines are dropped on a full SharedFlow buffer (`AppLogHub.kt:131-133`) but counted (`:54-61`); WARNING/ERROR get a second bounded copy (`:63-93`, `:141-150`). Process death loses all logs; counters are only visible in a later snapshot.
10. **No DB-level encryption** — **open (P2)**. `AppDatabase.getInstance` uses a plain `Room.databaseBuilder` with no `openHelperFactory` (`AppDatabase.kt:73-86`). Only `password` is encrypted at the repository boundary (`ServerRepositoryImpl.kt:279`, `:301`); hosts, usernames, rules, whitelist, host pins and app usage are plaintext inside the sandbox.
11. **Exported Download files** — **open (P2)**. Logs and CSV are written to shared `Download/` through MediaStore (`LogViewModel.kt:246-273`; `DomainStatsActions.kt:147-180`). They survive uninstall, have no expiry, and the CSV is not redacted. Log export itself is redacted by default (item 3).
12. **No app-launch lock; screenshot protection now partial** — **partially mitigated (P1/P3)**. `MainActivity` still renders the UI without a gate, but `FLAG_SECURE` is set on its window before `setContent` (`ui/MainActivity.kt:83`, in `onCreate` `:79-87`), so system screenshots/recording are blocked and the recents thumbnail is blanked. Remaining: the flag is per-window (Compose dialogs such as `HostKeyTrustDialog`, toasts and the notification shade may not inherit it; per-window PASS only from device checklist S53), adb on debug builds and root still read app data, another device can photograph the screen, and there is no user opt-out. The existing `biometricUnlock` preference only marks newly created keys (`SettingsDataStore.kt:119-121` → `SshKeyManager`), it is not an app lock.
13. **No certificate pinning** — **open (P2)**. The only TLS policy is the platform default with system anchors (`app/src/main/res/xml/network_security_config.xml:3-8`); a compromised or OEM-installed system CA intercepts ad-block/domain-list and exit-IP fetches. User-installed CAs are correctly not trusted.
14. **Plaintext DNS in SYSTEM/SPLIT modes** — **open by protocol (P2)**. The protected socket talks UDP/53 to the physical resolver (`DnsSystemResolver.kt:123-149`, the same protected-socket pattern as the data-plane `sendDnsOverProtectedSocket`); plaintext DNS is inherent to the protocol, and the VPN-side fake-IP path does not apply in those modes. The REMOTE mode sends DNS inside SSH.

## 6. Out of scope and assumptions

Assumptions:

- The device is not rooted, the OS and its verified boot chain are not malicious, and the app sandbox + file-based encryption work as designed. A malicious OS can read memory, hook the app, or use the Keystore while the app runs.
- The SSH server is operated by the user or a party the user chooses to trust for plaintext; it is not assumed honest for confidentiality against itself.
- The user can perform out-of-band fingerprint verification (`ssh-keygen -lf`) when the UI shows a fingerprint.
- An on-path attacker can MITM the network but cannot break the SSH cryptography.
- The build host and Gradle/Android toolchain are trusted; the Maven mirror *serving* the artifacts is not (that is TM-14).

Out of scope: root/jailbreak-only attacks and post-exploitation of a rooted device; physical coercion of the user; malicious accessibility services or input methods; a compromised OEM/OS update; Play Store distribution policy (`QUERY_ALL_PACKAGES` review, data-safety forms) because distribution is sideload/CI; traffic analysis and legal subpoena; quantum cryptanalysis (PQ KEX is a forward-looking mitigation, not a guarantee); server-side hardening of the VPS (covered by `docs/server-setup.md`); the correctness of Android's Keystore hardware.

## 7. Recommended next controls (mapped to streams)

| # | Control | Closes / reduces | Owner |
|---|---|---|---|
| C1 | Explicit first-connect trust dialog + `HostKeyTrustGate` with bounded wait, no-UI fast fail, single pending per `host:port`, and no pin write before approval | TM-01 (P0); also the provisioning first session | Stream 1 plan (`2026-12-23-host-key-trust-plan.md` §2-§5) |
| C2 | known_hosts v2: standard fingerprint formula, atomic temp+fsync+rename write, `saveIfAbsent`, v1 migration with backup, corruption stays fail-closed | TM-02, §5.7 | Stream 6 (file owner) then stream 1 (gate) |
| C3 | Health probe: keep HTTP only if the certificate cannot validate, otherwise pick an HTTPS endpoint whose SAN matches; never force TLS with a mismatched hostname | TM-11 | Stream 2 |
| C4 | Extend redaction to single-label hosts/usernames/app names; mark clipboard `EXTRA_IS_SENSITIVE`; redact or gate the CSV export with an explicit warning | TM-12, §5.3, §5.11 | Stream 3 follow-up |
| C5 | Add Gradle dependency verification metadata + lockfiles; drop third-party mirrors from release builds (or use a repository content filter); pin GitHub Actions by commit SHA | TM-14, §5.4 | New build-security item (no stream yet) |
| C6 | Decide on SQLCipher vs. expanding column encryption; encrypt or tokenize `app_usage_daily` if kept long-term | TM-04, TM-17, §5.10 | Deferred (host-key plan lists SQLCipher as a non-goal) |
| C7 | App-launch biometric lock (the existing `biometricUnlock` setting currently only marks keys) and a "leave app" clipboard/export policy | TM-18 | New UX/security item |
| C8 | Replace `QUERY_ALL_PACKAGES` with `<queries>` / declared package visibility where the whitelist UI allows it | TM-16, §5.5 | New item, needs device verification |
| C9 | Downloads hygiene: `IS_PENDING` during write, an in-app export directory or expiring files, and a confirmation that names the data being exported | §5.11 | Stream 3 follow-up |
| C10 | Keep release signing fail-closed and add secret scanning + least-privilege CI; never upload the keystore as an artifact | TM-15, §5.6 | Stream 4 follow-up |
| C11 | Audit-ring/log-loss follow-up: persist nothing by default, but make the snapshot's `日志丢弃`/`审计日志` counters part of the support bundle | TM-13, §5.9 | Stream 10 follow-up |
| C12 | Zeroize password material (`CharArray`/`ByteArray`) where feasible; document the immutable-`String` limitation | TM-03 | P3 new item |
| C13 | **`FLAG_SECURE` done** for the activity window (covers server list, logs, domain stats and the rest of the UI; set before `setContent`, `ui/MainActivity.kt:83`); still open: per-window coverage (dialogs/toasts/notification shade) and an optional app-launch biometric lock | TM-18, TM-25, §5.12 | New UX/security item |
| C14 | Cap list content complexity (line count / rule length) and validate fetched rules before compiling; keep the 20 MB byte cap as is | TM-27 | New item in `RemoteListFetcher` consumers |

## 8. What I could not verify

- **No execution.** I did not run Gradle, the unit tests, or the app on a device. Claims about runtime behavior (Keystore backing, biometric invalidation, `getConnectionOwnerUid` availability, MediaStore visibility of exports on Android 13) come from code reading and the project's documented device findings, not from this review.
- **Release fail-closed is code-read only.** I verified the `taskGraph.whenReady` check at `app/build.gradle.kts:174-192` and the CI fingerprint step, but did not trigger them.
- **Mirror integrity is unproven either way.** I did not resolve dependencies, so I cannot say whether the mirrors currently serve the same bytes as google/Maven Central; the finding is structural (no verification metadata), not an observed compromise.
- **Redaction quality** was assessed by reading `LogRedaction.kt` and its documented heuristics, not by diffing real exported logs against real domains.
- **Clipboard behavior** is described from `LogViewModel.copyToClipboard`; I did not observe an actual copy on a device.
- **I did not read every source file.** The review covers the manifest, network-security/backup rules, known-hosts, credential/key handling, logging, settings persistence, the SOCKS/auth path, the prober, the boot/self-start path, and the build/CI signing sections. Files outside that set are only referenced through documented facts in AGENTS.md.

## Rolling status (2026-12-23)

Same-day update of the four rows that moved after the review above. Every other row, priority and
§5 item is unchanged; where this block and an older §5 item disagree, this block is current.

- **TM-01 · open (P0), not fixed.** Trust policy, coordinator and dialog exist
  (`domain/vpn/HostKeyTrustDecision.kt`, `data/remote/ssh/HostKeyTrustCoordinator.kt`,
  `ui/component/HostKeyTrustDialog.kt`), but **production wiring is pending**: `HostKeyTrustGate` /
  `pendingHostKeyTrust` are absent from main source, and `check()` still calls `saveTofu()` on
  `Absent` and returns `OK` (`JschKnownHosts.kt:428-432`, `saveTofu` `:474-494`).
- **TM-02 · partial (P1).** The **atomic known_hosts write landed**: temp file in the same directory
  → fsync → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)`, plain-replace fallback, temp file
  removed on failure (`JschKnownHosts.kt:41-78`; call sites `:227`, `:246`, `:324`, `:341`).
  Remaining: delete/"clear data" without a DB pin still re-TOFUs silently; DB/file conflict is only
  visible in the edit screen; v2 format + migration pending.
- **TM-12 · partial (P1).** Redaction now also masks URL userinfo (`scheme://user[:pass]@` → `***@`),
  IPv6 zone IDs and `·[ ]host:port` (one optional space) (`LogRedaction.kt:14-16`, `:23-25`,
  `:52-65`, `:81`, `:140`, `:160`, `:163`). Residuals unchanged: URL path/query, email local part,
  single-label host, TLD allowlist, user can disable; CSV export unredacted; clipboard not marked
  sensitive.
- **TM-18 · partial (P1).** `FLAG_SECURE` is now set on the MainActivity window before `setContent`
  (`ui/MainActivity.kt:83`). Residual: per-window (dialogs such as `HostKeyTrustDialog`, toasts and
  the notification shade may not inherit it), adb (debug builds) / root, photographing the screen,
  no user opt-out; still no app-launch lock.

Status counts for the four rows: **0 fully fixed · 3 partial (TM-02, TM-12, TM-18) · 1 open
(TM-01)**; one sub-control (the atomic known_hosts write) is fixed. Static review only: no Gradle,
no device; per-window `FLAG_SECURE` behavior is unverified until device checklist S53, and
redaction quality until a real exported log is diffed.
