package cn.srv0.sshinjector.data.remote.config

import android.content.Context
import android.util.Log
import cn.srv0.sshinjector.data.remote.ssh.ExecResult
import cn.srv0.sshinjector.data.remote.ssh.RemoteCommandExecutor
import cn.srv0.sshinjector.data.remote.ssh.SshConnectionTarget
import cn.srv0.sshinjector.domain.model.LoginCredential
import cn.srv0.sshinjector.domain.model.ServerProvisionerContract
import cn.srv0.sshinjector.domain.model.ServerProvisioning
import cn.srv0.sshinjector.domain.model.ServerProvisioning.Step
import cn.srv0.sshinjector.domain.obs.LogLevel
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.HostKeyPresentation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 服务器端一键配置编排器。
 *
 * 安全设计：
 *  - 脚本内容硬编码于 assets，SHA-256 硬编码于代码；
 *    执行前上传服务器并本地校验 sha256sum，防止传输/落盘被篡改。
 *  - 公钥经 stdin 传递，不做 shell 参数拼接，杜绝注入。
 *  - sshd 修改前备份，仅当 `sshd -t` 通过且配置 owner/permission 正确时才 reload。
 *  - sudo 密码仅经 stdin、-p '' 静默传输，不落日志。
 */
@Singleton
class ServerProvisioner
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val commandExecutor: RemoteCommandExecutor,
    ) : ServerProvisionerContract {
        private val tag = "ServerProvisioner"

        /** 脚本加载器；测试可替换为文件读取（避免依赖 Android assets） */
        @androidx.annotation.VisibleForTesting
        internal var scriptLoader: () -> String = {
            val input = context.assets.open("ssh_setup_script.sh")
            input.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }

        /** 从 assets 读取配置脚本（运行时事实来源；哈希在构建期测试中校验一致） */
        private fun loadScript(): String = scriptLoader()

        override fun provision(
            login: LoginCredential,
            publicKey: String,
        ): Flow<ServerProvisioning.ProvisionEvent> =
            callbackFlow {
                val job =
                    launch(Dispatchers.IO) {
                        try {
                            val outcome = runProvision(login, publicKey, ::trySend)
                            trySend(ServerProvisioning.ProvisionEvent.Finished(outcome))
                        } catch (e: CancellationException) {
                            // 取消是正常收尾, 不能伪装成一次失败并把 ERROR 写进归因
                            throw e
                        } catch (e: Exception) {
                            Log.w(tag, "provision failed", e)
                            trySend(
                                ServerProvisioning.ProvisionEvent.Finished(
                                    ServerProvisioning.Outcome.Failed(
                                        step = null,
                                        message = e.message ?: "provision failed",
                                    ),
                                ),
                            )
                        } finally {
                            close()
                        }
                    }
                awaitClose {
                    job.cancel()
                }
            }

        private suspend fun runProvision(
            login: LoginCredential,
            publicKey: String,
            emit: (ServerProvisioning.ProvisionEvent) -> Unit,
        ): ServerProvisioning.Outcome {
            // 一次 provisioning 会开多个 JSch 会话 (每个 exec 一条), 每把主机密钥都要核对一致:
            // 全部一致才预置指纹; 不一致 = 负载均衡池/多机同名或 MITM, 无法区分, 宁可不钉。
            val hostKeys = HostKeyCollector()
            // ---- Step 1: 权限检测（先 root 后 sudo）----
            step(emit, Step.DETECT_PRIVILEGE)
            val sudoPrefix = detectSudoPrefix(login, hostKeys)
            if (sudoPrefix == null) {
                logHostKeyOutcome(login, hostKeys)
                return ServerProvisioning.Outcome.LocalOnly("账户无 root/sudo 权限", hostKeys.pin)
            }

            // ---- Step 2: 上传脚本 + 校验 SHA-256 ----
            // runId 本地生成（UUID 无 `-` 后取 12 位），本轮所有 exec 复用同一后缀 —— 远端不再出现
            // shell PID 变量（每次 execSingleShot 都是新 JSch session，远端 PID 不同 → 路径对不上）。
            val rawRunId = UUID.randomUUID().toString()
            val runId = rawRunId.replace("-", "").take(12)
            step(emit, Step.UPLOAD_SCRIPT)
            val script = loadScript()
            val scriptHash = sha256(script.toByteArray(Charsets.UTF_8))
            if (scriptHash != ServerProvisioning.SETUP_SCRIPT_SHA256) {
                Log.e(tag, "local script hash mismatch: $scriptHash")
                return ServerProvisioning.Outcome.Failed(
                    Step.UPLOAD_SCRIPT,
                    "本机脚本哈希校验失败（构建期漂移）",
                )
            }
            val uploaded = uploadAndVerifyScript(login, sudoPrefix, script, scriptHash, runId, hostKeys)
            val scriptPath = uploaded.scriptPath ?: return uploaded.outcome
            val paths = TempPaths(scriptPath, "/tmp/sshinjector_pubkey_$runId.pub")

            // ---- Step 3-5: 上传公钥 + 执行脚本 + 验证 ----
            val executeError =
                uploadAndRun(login, sudoPrefix, publicKey, paths, emit, hostKeys)
            if (executeError != null) return executeError

            // ---- Done ----
            step(emit, Step.DONE)
            logHostKeyOutcome(login, hostKeys)
            return ServerProvisioning.Outcome.FullSuccess(ServerProvisioning.TUNNEL_ACCOUNT, hostKeys.pin)
        }

        /** 本轮供装使用的远端临时路径（脚本 + 公钥），同一 runId 派生，前后一致 */
        private data class TempPaths(
            val scriptPath: String,
            val pubKeyPath: String,
        )

        /** 上传公钥、执行脚本、验证配置；成功返回 null，失败返回对应 Outcome */
        @Suppress("LongParameterList") // 一次性上传上下文; 拆 data class 只增胶水
        private suspend fun uploadAndRun(
            login: LoginCredential,
            sudoPrefix: String,
            publicKey: String,
            paths: TempPaths,
            emit: (ServerProvisioning.ProvisionEvent) -> Unit,
            hostKeys: HostKeyCollector,
        ): ServerProvisioning.Outcome? {
            val scriptPath = paths.scriptPath
            val pubKeyPath = paths.pubKeyPath
            step(emit, Step.UPLOAD_PUBKEY)
            if (!isValidPublicKey(publicKey)) {
                exec(login, sudoPrefix, "rm -f $scriptPath", hostKeys = hostKeys)
                return ServerProvisioning.Outcome.Failed(Step.UPLOAD_PUBKEY, "公钥格式非法")
            }
            // 上传公钥的 exec 结果必须检查: 上传失败 (连接断/权限拒绝) 时若继续执行脚本,
            // 脚本读到空/缺失的公钥文件, 最终只会报出一个误导性的 EXECUTE_SCRIPT 失败。
            val pubKeyUpload =
                exec(login, sudoPrefix, "cat > $pubKeyPath", publicKey.toByteArray(Charsets.UTF_8), hostKeys)
            if (pubKeyUpload.exitCode != 0) {
                Log.e(tag, "pubkey upload failed: exit=${pubKeyUpload.exitCode} ${pubKeyUpload.stderr}")
                exec(login, sudoPrefix, "rm -f $scriptPath $pubKeyPath", hostKeys = hostKeys)
                return ServerProvisioning.Outcome.Failed(
                    Step.UPLOAD_PUBKEY,
                    pubKeyUpload.stderr.ifBlank { "上传公钥失败 (exit ${pubKeyUpload.exitCode})" },
                )
            }

            step(emit, Step.EXECUTE_SCRIPT)
            val run = exec(login, sudoPrefix, "sh $scriptPath $pubKeyPath", hostKeys = hostKeys)
            if (run.exitCode != 0) {
                Log.e(tag, "script failed: ${run.stderr}")
                exec(login, sudoPrefix, "rm -f $scriptPath $pubKeyPath", hostKeys = hostKeys)
                return ServerProvisioning.Outcome.Failed(
                    Step.EXECUTE_SCRIPT,
                    run.stderr.ifBlank { run.stdout }.ifBlank { "exit ${run.exitCode}" },
                )
            }

            step(emit, Step.VERIFY)
            // 整个验证必须整体跑在 sudoPrefix 下: 旧实现只把 sudo 前缀加在 `id` 上,
            // `&&` 之后的 grep/test 以普通用户身份执行, 读 /etc/ssh/sshd_config 权限不足时
            // 会把一个已正确配置的服务器误判成 VERIFY 失败。用 `sh -c "..."` 包住整段,
            // exec() 的 sudoPrefix 便作用于整条命令 (同时保留 dropbear marker 检查)。
            val verifyBody =
                "id ${ServerProvisioning.TUNNEL_ACCOUNT} && (" +
                    "grep -c 'Match User ${ServerProvisioning.TUNNEL_ACCOUNT}' /etc/ssh/sshd_config || " +
                    "test -f /etc/dropbear/sshinjector.configured)"
            val verify = exec(login, sudoPrefix, "sh -c \"$verifyBody\"", hostKeys = hostKeys)
            if (verify.exitCode != 0) {
                exec(login, sudoPrefix, "rm -f $scriptPath $pubKeyPath", hostKeys = hostKeys)
                return ServerProvisioning.Outcome.Failed(Step.VERIFY, "配置验证失败: ${verify.stderr}")
            }
            exec(login, sudoPrefix, "rm -f $scriptPath $pubKeyPath", hostKeys = hostKeys)
            return null
        }

        /** 脚本上传结果：scriptPath 非空表示成功；否则 outcome 为失败原因 */
        private data class ScriptUpload(
            val scriptPath: String?,
            val outcome: ServerProvisioning.Outcome,
        )

        /** 上传脚本到服务器并在远端校验 SHA-256 */
        @Suppress("LongParameterList") // 同上: 脚本上传的完整上下文
        private suspend fun uploadAndVerifyScript(
            login: LoginCredential,
            sudoPrefix: String,
            script: String,
            scriptHash: String,
            runId: String,
            hostKeys: HostKeyCollector,
        ): ScriptUpload {
            val scriptPath = "/tmp/sshinjector_setup_$runId.sh"
            val writeScriptCmd = "cat > $scriptPath && chmod 700 $scriptPath && sha256sum $scriptPath"
            val upload = exec(login, sudoPrefix, writeScriptCmd, script.toByteArray(Charsets.UTF_8), hostKeys)
            if (upload.exitCode != 0) {
                // 上传失败 (连接断/权限拒绝) 不等于内容被篡改: 不能误报 TamperDetected
                Log.e(tag, "script upload failed: exit=${upload.exitCode} ${upload.stderr}")
                exec(login, sudoPrefix, "rm -f $scriptPath", hostKeys = hostKeys)
                return ScriptUpload(
                    null,
                    ServerProvisioning.Outcome.Failed(
                        Step.UPLOAD_SCRIPT,
                        upload.stderr.ifBlank { "上传脚本失败 (exit ${upload.exitCode})" },
                    ),
                )
            }
            val remoteHash = extractSha256(upload.stdout)
            if (remoteHash != scriptHash) {
                Log.e(tag, "remote script hash mismatch: remote=$remoteHash expected=$scriptHash")
                exec(login, sudoPrefix, "rm -f $scriptPath", hostKeys = hostKeys)
                return ScriptUpload(null, ServerProvisioning.Outcome.TamperDetected(scriptHash, remoteHash))
            }
            return ScriptUpload(scriptPath, ServerProvisioning.Outcome.Failed(Step.UPLOAD_SCRIPT, ""))
        }

        private fun step(
            emit: (ServerProvisioning.ProvisionEvent) -> Unit,
            step: Step,
        ) {
            emit(ServerProvisioning.ProvisionEvent.StepStarted(step))
        }

        private suspend fun detectSudoPrefix(
            login: LoginCredential,
            hostKeys: HostKeyCollector,
        ): String? {
            // root 直接执行
            val id = exec(login, null, "id -u", hostKeys = hostKeys)
            if (id.exitCode < 0) {
                // exec 的 -1 = SSH 连接/认证失败, 不是"没有 root": 必须冒泡成可重试失败,
                // 否则用户会看到误导性的「账户无 root/sudo 权限」
                error("SSH 连接或认证失败: ${id.stderr}")
            }
            if (id.exitCode == 0 && id.stdout.trim() == "0") {
                return ""
            }
            // sudo 免密
            val sudoNopass = exec(login, null, "sudo -n -p '' true", hostKeys = hostKeys)
            if (sudoNopass.exitCode < 0) {
                error("SSH 连接或认证失败: ${sudoNopass.stderr}")
            }
            if (sudoNopass.exitCode == 0) {
                return "sudo -n"
            }
            // sudo 需要密码（经 stdin 传入）
            if (!login.password.isNullOrEmpty()) {
                // 必须传 SUDO_WITH_PASSWORD 作为 prefix：exec() 仅在 prefix == SUDO_WITH_PASSWORD 时
                // 把密码前置进 stdin；传 null 会导致 `sudo -S` 读到 EOF、探测恒失败 → 永远落 LocalOnly。
                val sudoPass = exec(login, SUDO_WITH_PASSWORD, "true", hostKeys = hostKeys)
                if (sudoPass.exitCode < 0) {
                    error("SSH 连接或认证失败: ${sudoPass.stderr}")
                }
                if (sudoPass.exitCode == 0) {
                    return SUDO_WITH_PASSWORD
                }
            }
            return null
        }

        /**
         * 单次远端命令。
         *
         * [hostKeys] 是必填参数 (无默认值): 每次 exec 都是一条新 SSH 会话, 它出示的主机密钥
         * 必须进同一个折叠器。可空默认值会让新增调用点静默漏采, 所以由编译器强制传入。
         */
        private suspend fun exec(
            login: LoginCredential,
            sudoPrefix: String?,
            command: String,
            stdin: ByteArray? = null,
            hostKeys: HostKeyCollector,
        ): ExecResult {
            val effective =
                if (sudoPrefix.isNullOrEmpty()) {
                    command
                } else {
                    "$sudoPrefix $command"
                }
            // sudo -S 需要从 stdin 首行读密码；将密码置于实际数据之前，避免 sudo 误读数据。
            // 密码是登录口令的内存副本: 与 JSch 侧 (`execSingleShot` 的 passwordBytes) 一致,
            // 无论成功/取消/异常都在 finally 里清零。[login.password] 是 String (不可清零),
            // 不在本函数范围内; 调用方传入的 [stdin] 不归本函数所有, 不得改写。
            var pass: ByteArray? = null
            var generatedStdin: ByteArray? = null
            try {
                val effectiveStdin =
                    if (sudoPrefix == SUDO_WITH_PASSWORD) {
                        val passBytes = login.password.orEmpty().toByteArray(Charsets.UTF_8)
                        pass = passBytes
                        val data = stdin
                        // 直接分配最终数组 (密码行 + 可选数据), 不产生只含密码的中间副本
                        val target = ByteArray(passBytes.size + 1 + (data?.size ?: 0))
                        System.arraycopy(passBytes, 0, target, 0, passBytes.size)
                        target[passBytes.size] = '\n'.code.toByte()
                        if (data != null) {
                            System.arraycopy(data, 0, target, passBytes.size + 1, data.size)
                        }
                        generatedStdin = target
                        target
                    } else {
                        stdin
                    }
                val result =
                    commandExecutor.execSingleShot(
                        target =
                            SshConnectionTarget(
                                host = login.host,
                                port = login.port,
                                username = login.username,
                                password = login.password,
                                keyAlias = null,
                            ),
                        stdinData = effectiveStdin,
                        command = effective,
                    )
                // 单一漏斗: 每次 exec 的会话主机密钥都进折叠器 (hostKeys 必填, 新增 exec 无法漏采)。
                hostKeys.observe(result.hostKey)
                return result
            } finally {
                pass?.fill(0)
                // 本函数构造的 stdin 副本 (含密码行) 用完即清; 只有当它是我们自己分配的数组时才清
                generatedStdin?.fill(0)
            }
        }

        /**
         * 主机指纹采集结果的一条可见记录 (无 adb 现场, 应用日志是唯一证据面)。
         *
         * 节流键固定为各自的静态前缀: host:port 是动态段, 进键会让每条都成新键 (节流失效并灌爆表)。
         * 两类告警**各用各的键** —— 共用一键时, 同一窗口内一条会压掉另一条, 而它们的成因完全不同
         * (冲突 = 多次会话给出不同密钥; 未记录 = 一次都没拿到), 压掉哪条都会误导排障。
         * 只在 provisioning 成功/本地保存时调用: 失败路径不保存服务器, 也就无所谓指纹。
         */
        private fun logHostKeyOutcome(
            login: LoginCredential,
            hostKeys: HostKeyCollector,
        ) {
            val endpoint = "${login.host}:${login.port}"
            when {
                hostKeys.conflict ->
                    VpnController.appLogThrottled(
                        "向导主机密钥不一致 · $endpoint",
                        level = LogLevel.WARNING,
                        throttleKey = "向导主机密钥不一致",
                    )
                hostKeys.pin == null ->
                    VpnController.appLogThrottled(
                        "向导未能记录主机指纹 · $endpoint",
                        level = LogLevel.WARNING,
                        throttleKey = "向导未能记录主机指纹",
                    )
                else -> {
                    // 成功钉住也留一行证据: 无 adb 时用它和服务器侧 ssh-keygen -lf 对账,
                    // 也与首次连接的 `SSH 协商 · 主机密钥=<type>` 对照 (类型必须一致)。
                    val pin = hostKeys.pin
                    VpnController.appLog(
                        "向导主机指纹 · $endpoint — ${pin?.keyType} ${pin?.fingerprintSha256}",
                        LogLevel.INFO,
                    )
                }
            }
        }

        private companion object {
            const val SUDO_WITH_PASSWORD = "sudo -S -p ''"
        }
    }

/**
 * 一次 provisioning 内多个 SSH 会话的主机密钥折叠 (纯逻辑, 单测见 ServerProvisionerTest)。
 *
 * 首值胜: 后续会话必须给出**完全相同**的类型 + 指纹。任一不同即 [conflict] 并丢弃 [pin]。
 * 同一端点短时间内给出两把密钥 = 负载均衡池 / 多台机器同名, 或 MITM, 两者无法区分:
 * 宁可"不钉"(首次连接照常弹确认), 也绝不随便选一把。
 */
internal class HostKeyCollector {
    var pin: HostKeyPresentation? = null
        private set

    var conflict: Boolean = false
        private set

    fun observe(next: HostKeyPresentation?) {
        if (next == null || conflict) return
        val current = pin
        if (current == null) {
            pin = next
        } else if (current.keyType != next.keyType || current.fingerprintSha256 != next.fingerprintSha256) {
            conflict = true
            pin = null
        }
    }
}
