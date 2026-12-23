package cn.srv0.sshinjector

import android.content.Context
import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_DOMAIN_SPLIT
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_REMOTE
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_SYSTEM
import cn.srv0.sshinjector.domain.vpn.DNS_MODE_WHITELIST
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel
import cn.srv0.sshinjector.ui.viewmodel.dnsModeLabel
import cn.srv0.sshinjector.ui.viewmodel.nextDnsMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class MainViewModelFormatTest {
    @Test
    fun `formatBytes handles bytes and negatives`() {
        assertEquals("0 B", MainViewModel.formatBytes(0))
        assertEquals("1023 B", MainViewModel.formatBytes(1023))
        assertEquals("-", MainViewModel.formatBytes(-1))
    }

    @Test
    fun `formatBytes handles kb mb gb`() {
        assertEquals("1.0 KB", MainViewModel.formatBytes(1024))
        assertEquals("1.5 KB", MainViewModel.formatBytes(1536))
        assertEquals("1.0 MB", MainViewModel.formatBytes(1024L * 1024))
        assertEquals("1.50 GB", MainViewModel.formatBytes(1024L * 1024 * 1024 + 1024L * 1024 * 1024 / 2))
    }

    @Test
    fun `formatDuration handles seconds and minutes`() {
        assertEquals("00:00:00", MainViewModel.formatDuration(0))
        assertEquals("00:00:59", MainViewModel.formatDuration(59_000))
        assertEquals("00:59:59", MainViewModel.formatDuration(3_599_000))
        assertEquals("01:00:00", MainViewModel.formatDuration(3_600_000))
    }

    @Test
    fun `formatDuration handles days and negatives`() {
        assertEquals("1d 01:01:00", MainViewModel.formatDuration(86_400_000L + 3_660_000L))
        assertEquals("-", MainViewModel.formatDuration(-1))
    }

    // ---- statusDisplay (connectivity-health spec UI 映射; 文案经资源解析, 见 statusStrings) ----

    @Test
    fun `status display shows connected only when verified`() {
        assertEquals(
            "已连接",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connected, verified = true),
                zh,
            ),
        )
        assertEquals(
            "网络验证中",
            MainViewModel.buildStatusDisplay(VpnState(status = VpnState.VpnStatus.Connected), zh),
        )
    }

    @Test
    fun `status display shows failing step when degraded`() {
        assertEquals(
            "连接异常 · 服务器通道",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connected, failedStep = HealthStep.TUNNEL),
                zh,
            ),
        )
    }

    @Test
    fun `status display attributes connect failure with step`() {
        assertEquals(
            "连接失败 · 账号认证",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Failed, failedStep = HealthStep.AUTH),
                zh,
            ),
        )
        assertEquals(
            "连接失败",
            MainViewModel.buildStatusDisplay(VpnState(status = VpnState.VpnStatus.Failed), zh),
        )
        // 连接失败的归因在 controller disconnect (state=Disconnected) 之后补写, 必须仍带步骤
        assertEquals(
            "连接失败 · 服务器连接",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Disconnected, failedStep = HealthStep.SSH),
                zh,
            ),
        )
    }

    @Test
    fun `status display maps transitional states`() {
        assertEquals("未连接", MainViewModel.buildStatusDisplay(VpnState(), zh))
        assertEquals(
            "连接中",
            MainViewModel.buildStatusDisplay(VpnState(status = VpnState.VpnStatus.Connecting), zh),
        )
        assertEquals(
            "断开中",
            MainViewModel.buildStatusDisplay(VpnState(status = VpnState.VpnStatus.Disconnecting), zh),
        )
    }

    @Test
    fun `status display shows each connect stage while connecting`() {
        assertEquals(
            "正在加载服务器配置",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.LOAD),
                zh,
            ),
        )
        assertEquals(
            "正在创建 VPN 接口",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.TUN),
                zh,
            ),
        )
        assertEquals(
            "正在连接 SSH",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.TUNNEL),
                zh,
            ),
        )
        assertEquals(
            "正在配置 DNS 拦截",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.DNS),
                zh,
            ),
        )
        assertEquals(
            "正在配置路由规则",
            MainViewModel.buildStatusDisplay(
                VpnState(status = VpnState.VpnStatus.Connecting, connectStage = ConnectStage.ROUTES),
                zh,
            ),
        )
    }

    @Test
    fun `status display connect failure takes precedence over stage`() {
        assertEquals(
            "连接失败 · 手机 VPN",
            MainViewModel.buildStatusDisplay(
                VpnState(
                    status = VpnState.VpnStatus.Connecting,
                    connectStage = ConnectStage.TUN,
                    failedStep = HealthStep.TUN,
                ),
                zh,
            ),
        )
    }

    // ---- 多语言防线 (DOM 解析 values/strings.xml, 不再自证) ----

    /**
     * 每个枚举必须显式登记 `labelRes`。这条锁的是"互换任意两个 labelRes"的回归 ——
     * 逐枚举断言, 而不是只断言"能解析出非空文案" (后者对调两个标签依然全绿)。
     */
    @Test
    fun `health step and connect stage labelRes are explicitly mapped`() {
        val expectedHealth =
            mapOf(
                HealthStep.SSH to R.string.health_step_ssh,
                HealthStep.AUTH to R.string.health_step_auth,
                HealthStep.PROXY to R.string.health_step_proxy,
                HealthStep.TUNNEL to R.string.health_step_tunnel,
                HealthStep.DNS to R.string.health_step_dns,
                HealthStep.REMOTE to R.string.health_step_remote,
                HealthStep.TUN to R.string.health_step_tun,
                HealthStep.FORWARD to R.string.health_step_forward,
            )
        assertEquals(
            "新增 HealthStep 必须在本测试显式登记 labelRes 映射",
            HealthStep.entries.toSet(),
            expectedHealth.keys,
        )
        expectedHealth.forEach { (step, res) ->
            assertEquals("HealthStep.${step.name}.labelRes 映射被改动或互换", res, step.labelRes)
        }

        val expectedStage =
            mapOf(
                ConnectStage.LOAD to R.string.connect_stage_load,
                ConnectStage.TUN to R.string.connect_stage_tun,
                ConnectStage.TUNNEL to R.string.connect_stage_tunnel,
                ConnectStage.DNS to R.string.connect_stage_dns,
                ConnectStage.ROUTES to R.string.connect_stage_routes,
            )
        assertEquals(
            "新增 ConnectStage 必须在本测试显式登记 labelRes 映射",
            ConnectStage.entries.toSet(),
            expectedStage.keys,
        )
        expectedStage.forEach { (stage, res) ->
            assertEquals("ConnectStage.${stage.name}.labelRes 映射被改动或互换", res, stage.labelRes)
        }
    }

    @Test
    fun `every health step and connect stage resolves through resources`() {
        HealthStep.entries.forEach { step ->
            val text = zh(step.labelRes)
            assertTrue("health step ${step.name} label empty", text.isNotBlank())
        }
        ConnectStage.entries.forEach { stage ->
            val text = zh(stage.labelRes)
            assertTrue("connect stage ${stage.name} label empty", text.isNotBlank())
        }
    }

    // ---- DNS 模式切换 (纯函数) ----

    @Test
    fun `nextDnsMode cycles through all four modes and wraps`() {
        assertEquals(DNS_MODE_SYSTEM, nextDnsMode(DNS_MODE_REMOTE))
        assertEquals(DNS_MODE_WHITELIST, nextDnsMode(DNS_MODE_SYSTEM))
        assertEquals(DNS_MODE_DOMAIN_SPLIT, nextDnsMode(DNS_MODE_WHITELIST))
        assertEquals(DNS_MODE_REMOTE, nextDnsMode(DNS_MODE_DOMAIN_SPLIT))
    }

    @Test
    fun `every dns mode resolves to its own resource label`() {
        val context = contextWith(zh)
        val labels =
            listOf(DNS_MODE_REMOTE, DNS_MODE_SYSTEM, DNS_MODE_WHITELIST, DNS_MODE_DOMAIN_SPLIT)
                .associateWith { dnsModeLabel(it, context) }
        // 四个模式必须各有文案 (相邻模式被互换时集合会只剩 3 个)
        assertEquals("four modes must have four distinct labels: $labels", 4, labels.values.toSet().size)
        labels.values.forEach { assertTrue("dns mode label must not be blank", it.isNotBlank()) }
        // 明确映射: 防止相邻模式文案被对调后只靠"非空"蒙混过关
        assertEquals(zh(R.string.dashboard_dns_remote), labels[DNS_MODE_REMOTE])
        assertEquals(zh(R.string.dashboard_dns_direct), labels[DNS_MODE_SYSTEM])
        assertEquals(zh(R.string.dashboard_dns_whitelist), labels[DNS_MODE_WHITELIST])
        assertEquals(zh(R.string.dashboard_dns_domain), labels[DNS_MODE_DOMAIN_SPLIT])
    }

    @Test
    fun `unknown dns mode falls back to the remote label`() {
        val context = contextWith(zh)
        assertEquals(zh(R.string.dashboard_dns_remote), dnsModeLabel(99, context))
        assertEquals(zh(R.string.dashboard_dns_remote), dnsModeLabel(-1, context))
    }

    // ---- Q0-3: ViewModel 一次性消息 (UiMessage) 全部走资源 ----

    /**
     * [viewModelMessageKeys] 的每一条都必须能在默认资源里解析。
     *
     * 用 [zh] 而不是 `assertTrue(list.isNotEmpty())`: 该 resolver 对未登记 id 显式抛错,
     * 所以"漏加 strings.xml"会直接红, 而不是静默通过。
     */
    @Test
    fun `viewmodel one-shot messages resolve through resources`() {
        viewModelMessageKeys.forEach { id ->
            assertTrue(
                "R.string 0x${Integer.toHexString(id)} 未在 values/strings.xml 登记 (Q0-3)",
                zh(id).isNotBlank(),
            )
        }
    }

    /** 四语种必须齐全: 新增 ViewModel 文案只加默认资源会让 en/ru 用户看到中文。 */
    @Test
    fun `viewmodel one-shot messages exist in every locale`() {
        val locales = listOf("values-en", "values-ru", "values-zh-rCN")
        val namesByLocale = locales.associateWith { stringNamesIn(it) }
        viewModelMessageKeys.forEach { id ->
            val name = fieldNameOf(id)
            namesByLocale.forEach { (locale, names) ->
                assertTrue(
                    "$locale 缺少 <string name=\"$name\"> (Q0-3 要求四语种齐全)",
                    name in names,
                )
            }
        }
    }

    /** 把 [resolver] 接到 mock Context 的 getString 上, 用真实 strings.xml 校验映射。 */
    private fun contextWith(resolver: (Int) -> String): Context {
        val context: Context = mock()
        whenever(context.getString(anyInt())).thenAnswer { invocation ->
            resolver(invocation.getArgument<Int>(0))
        }
        return context
    }

    private companion object {
        private val resDir = File("src/main/res")

        /**
         * Q0-3 新增的 ViewModel 一次性消息 key: 改 ViewModel 的 `UiMessage.Res(...)` 时必须同步本表,
         * 于是"资源漏登记 / 只加了一种语言"都会被下面两条用例拦住。
         */
        private val viewModelMessageKeys =
            listOf(
                R.string.server_list_error_load,
                R.string.server_list_error_delete,
                R.string.server_list_error_set_default,
                R.string.server_list_error_toggle_default,
                R.string.server_list_error_missing,
                R.string.server_list_error_start_vpn,
                R.string.server_list_error_disconnect_vpn,
                R.string.server_edit_error_load_keys,
                R.string.server_edit_error_load_fingerprint,
                R.string.server_edit_fingerprint_reset,
                R.string.server_edit_error_reset_fingerprint,
                R.string.server_edit_error_generate_key,
                R.string.server_edit_error_load,
                R.string.server_edit_error_save,
                R.string.server_edit_error_delete,
                R.string.wizard_error_key_generate,
                R.string.wizard_error_public_key,
                R.string.wizard_error_tampered,
                R.string.wizard_error_save,
                R.string.key_error_load,
                R.string.key_error_generate,
                R.string.key_error_import,
                R.string.key_error_delete,
                R.string.key_algorithm_ecdsa_p384,
            )

        /** 某个 locale 目录里 `strings.xml` 声明的全部 `<string name>`。 */
        private fun stringNamesIn(localeDir: String): Set<String> {
            requireAppWorkingDir()
            val file = File(resDir, "$localeDir/strings.xml")
            assertTrue("$file 不存在", file.isFile)
            val nodes =
                DocumentBuilderFactory
                    .newInstance()
                    .newDocumentBuilder()
                    .parse(file)
                    .getElementsByTagName("string")
            return (0 until nodes.length).mapTo(HashSet()) { (nodes.item(it) as Element).getAttribute("name") }
        }

        /** `R.string` id → 字段名 (= XML 里的 `name`), 用于跨 locale 比对。 */
        private fun fieldNameOf(id: Int): String =
            R.string::class.java.declaredFields
                .firstOrNull { candidate ->
                    candidate.isAccessible = true
                    candidate.getInt(null) == id
                }?.name
                ?: throw AssertionError("R.string 里找不到 id 0x${Integer.toHexString(id)} 对应的字段")

        /**
         * 工作目录哨兵: 只有 cwd = `app/` 时相对路径 `src/main/res` 才成立。换 IDE/CI
         * 工作目录后这里必须先红, 否则"读不到资源"会被误判成通过。
         */
        private fun requireAppWorkingDir() {
            assertTrue(
                "working dir must be app/ (cwd=${File(".").absolutePath}, " +
                    "expected ${resDir.absolutePath} to be a directory)",
                resDir.isDirectory,
            )
        }

        /**
         * 直接解析 `values/strings.xml` 构建 `R.string -> 默认文案` resolver。
         *
         * 不再手抄常量表 —— 手抄表只能证明"测试和它自己一致", 生产文案改了照样绿。
         * `R.string` 是运行时生成的 int, 用反射取 name 与 XML 的 `name` 对齐;
         * 任何未在 XML 中出现的 id 在 [zh] 里显式抛错 (不静默回退旧表)。
         */
        private fun loadDefaultStrings(): Map<Int, String> {
            requireAppWorkingDir()
            val stringsXml = File(resDir, "values/strings.xml")
            assertTrue("$stringsXml 不存在 (路径/工作目录不对)", stringsXml.isFile)
            val doc =
                DocumentBuilderFactory
                    .newInstance()
                    .newDocumentBuilder()
                    .parse(stringsXml)
            val byName = HashMap<String, String>()
            val nodes = doc.getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                val name = el.getAttribute("name")
                if (name.isEmpty()) continue
                byName[name] = el.textContent
            }
            val byId = HashMap<Int, String>()
            R.string::class.java.declaredFields.forEach { field ->
                field.isAccessible = true
                byName[field.name]?.let { byId[field.getInt(null)] = it }
            }
            return byId
        }

        val strings: Map<Int, String> by lazy { loadDefaultStrings() }

        val zh: (Int) -> String = { id ->
            strings[id] ?: throw AssertionError(
                "R.string 0x${Integer.toHexString(id)} 未能在 values/strings.xml 中解析到 —— " +
                    "新增文案未落资源 / 工作目录不是 app/ " +
                    "(解析失败必须显式失败, 不回退旧表)",
            )
        }
    }
}
