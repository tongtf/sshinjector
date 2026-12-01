package cn.srv0.sshinjector

import cn.srv0.sshinjector.domain.model.ConnectStage
import cn.srv0.sshinjector.domain.model.HealthStep
import cn.srv0.sshinjector.domain.model.VpnState
import cn.srv0.sshinjector.ui.viewmodel.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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

    private companion object {
        private val resDir = File("src/main/res")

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
