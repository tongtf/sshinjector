package cn.srv0.sshinjector.ui.screen.settings

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.domain.model.VpnState.VpnStatus
import cn.srv0.sshinjector.domain.usecase.DomainIpResolver
import cn.srv0.sshinjector.domain.usecase.ResolvePath
import cn.srv0.sshinjector.domain.usecase.VpnController
import cn.srv0.sshinjector.domain.vpn.AppUidProbe
import cn.srv0.sshinjector.domain.vpn.DomainStatsCsv
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 清空内存统计 (含淘汰计数)。 */
internal fun DomainStatsViewModel.clear() {
    viewModelScope.launch {
        withContext(Dispatchers.Default) {
            synchronized(allRowsLock) {
                store.clear()
                allRows = emptyList()
                // 清空既重置数据 (在途刷新/解析的旧快照不得写回), 也是一次发布 (在途渲染不得再写 state)
                dataGeneration.incrementAndGet()
                publishGeneration.incrementAndGet()
            }
        }
        // 成员关系由已清空的行推导而来; 待确认建议本身不是统计行, 保留 (marks 只留它们的 pending 标记)
        synchronized(membershipLock) { membership = emptyMap() }
        val pendingMarks = mergePending(emptyMap(), suggestionStore.state.value)
        mutableState.update {
            it.copy(
                rows = emptyList(),
                total = 0,
                trimmed = 0,
                appLabels = emptyMap(),
                marks = pendingMarks,
                domainExits = emptyMap(),
                routingSuggestions = emptyList(),
                message = DomainStatsViewModel.MSG_CLEARED,
            )
        }
    }
}

/**
 * 对单个域名解析真实 IP, 结果回写统计条目并刷新。
 *
 * 路径由页面开关决定 (设计 §7.2): 默认**本地视角** (受保护 socket 直查); 开关打开时先走远端
 * (池内会话 exec `getent ahosts`), 远端不可用则**静默回退本地**并在页面标注
 * `本地视角 (远端不可用)` —— 远端腿的裁决/日志全在 [DomainIpResolver] 里。
 *
 * 单飞: 已有解析在跑时直接忽略 (同时只允许一个解析)。两条腿都是阻塞调用, 由 resolver 保证
 * 离开调用线程。
 */
internal fun DomainStatsViewModel.resolveRealIp(domain: String) {
    if (mutableState.value.resolving != null) return
    mutableState.update { it.copy(resolving = domain) }
    viewModelScope.launch {
        try {
            val result = domainIpResolver.resolve(domain, mutableState.value.useRemoteResolve)
            val fellBack = result.path == ResolvePath.LOCAL_FALLBACK
            if (result.ips.isEmpty()) {
                mutableState.update {
                    it.copy(
                        resolving = null,
                        message = DomainStatsViewModel.MSG_IP_UNAVAILABLE,
                        remoteUnavailable = fellBack,
                    )
                }
                return@launch
            }
            withContext(Dispatchers.Default) {
                val generation = dataGeneration.incrementAndGet()
                store.attachRealIp(domain, result.ips)
                // 数据代际在取快照前已自增; 若期间被清空/再刷新超越 (replace 返回 false), 本次结果不再写缓存
                if (replaceAllRowsIfCurrent(generation, store.snapshot())) {
                    publishRows(publishGeneration.incrementAndGet())
                }
            }
            mutableState.update {
                it.copy(
                    resolving = null,
                    message = if (fellBack) DomainStatsViewModel.MSG_REMOTE_UNAVAILABLE else null,
                    remoteUnavailable = fellBack,
                )
            }
        } catch (_: Exception) {
            mutableState.update { it.copy(resolving = null, message = DomainStatsViewModel.MSG_RESOLVE_FAILED) }
        }
    }
}

/**
 * 「使用远端解析 (经 SSH)」开关 (默认关): 只写 DataStore, 页面状态由 init 的 collector 回流
 * (单一真相, 避免两处各写一份)。切开关时清掉上一次的"远端不可用"标注 (`remoteUnavailable`)。
 */
internal fun DomainStatsViewModel.setUseRemoteResolve(enabled: Boolean) {
    mutableState.update { it.copy(remoteUnavailable = false) }
    viewModelScope.launch { settingsDataStore.setUseRemoteResolve(enabled) }
}

/**
 * 「按应用 uid (P2) 可行性探针」: 只读诊断, 结论进 [AppUidProbe] 的应用内日志 + 页面弹窗
 * (弹窗可**复制**结果文本 —— 无 adb 时用户要能把它贴出来)。
 *
 * 动机是"先取证再设计": 连接→uid 的能力能不能用只有真机说了算, 所以在写任何 `appUid` 进
 * 数据模型之前, 把结果变成一条可回报的证据 (设计附录 A)。
 * 纯查询 (反射 + app-op 查询), 不做 IO 也不改状态, 但仍放 Default 线程 (反射首次解析可能
 * 触发类加载)。
 *
 * [VpnController.appUidDiagnostics] 一起带上是**关键**: 环回探针拿不到归属是预期结果, 真正
 * 说明 ④ 是否可用的是数据面命中率 (2026-10-19 真机: 探针 NO_OWNER 而数据面 `命中 7/105`)。
 */
internal fun DomainStatsViewModel.probeAppUid() {
    if (mutableState.value.appUidProbe != null) return
    // 结果在探针结束时才写进 state, 只靠上面那行挡不住"探针在途时再点一次" → 用独立在途标志
    if (!probeInFlight.compareAndSet(false, true)) return
    viewModelScope.launch {
        try {
            // 该 API 只对**活动** VpnService 开放: 未连接时调用必然 SecurityException, 那不是结论
            val vpnActive = vpnController.vpnState.value.status == VpnStatus.Connected
            // 数据面计数是纯诊断: 取不到就退化成空串 (probe 会把该项标注成"没取到")
            val dataPlane = runCatching { vpnController.appUidDiagnostics() }.getOrDefault("")
            val result = withContext(Dispatchers.Default) { appUidProbe.probe(vpnActive, dataPlane) }
            mutableState.update { it.copy(appUidProbe = result) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 探针本身失败: 没有结论可弹 (不留半成品), 用户可再点一次重试
        } finally {
            probeInFlight.set(false)
        }
    }
}

/** 页面消费掉探针结果 (用户读完/复制后关掉弹窗, 避免每次重组重弹)。 */
internal fun DomainStatsViewModel.consumeAppUidProbe() {
    mutableState.update { it.copy(appUidProbe = null) }
}

/**
 * 导出全量快照为 CSV 到系统"下载"目录 (MediaStore, 无需权限), 成功返回文件名。
 * 结果同样写入 [DomainStatsUiState.message] 供页面 Toast。
 */
internal suspend fun DomainStatsViewModel.exportCsv(context: Context): Result<String> =
    withContext(Dispatchers.IO) {
        try {
            // 应用列 (④): uid 是数据面的机器事实, 应用名由展示层按需解析 ——
            // 与页面「应用」列同口径 (超出 [MAX_APP_LABELS] 或解析不到时退化成 `uid N`)。
            val rows = store.snapshot()
            val text = DomainStatsCsv.render(rows, resolveAppLabels(rows))
            val fileName = DomainStatsCsv.fileName(System.currentTimeMillis())
            val values =
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
            val uri =
                context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@withContext exportFailure()
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
            } ?: return@withContext exportFailure()
            mutableState.update { it.copy(message = DomainStatsViewModel.MSG_EXPORT_OK) }
            Result.success(fileName)
        } catch (e: CancellationException) {
            // 导航离开取消导出: 不是失败, 不上报 MSG_EXPORT_FAILED
            throw e
        } catch (e: Exception) {
            mutableState.update { it.copy(message = DomainStatsViewModel.MSG_EXPORT_FAILED) }
            Result.failure(e)
        }
    }

/** 消费一次性消息 (页面 Toast 后调用)。 */
internal fun DomainStatsViewModel.consumeMessage() {
    mutableState.update { it.copy(message = null) }
}

internal fun DomainStatsViewModel.exportFailure(): Result<String> {
    mutableState.update { it.copy(message = DomainStatsViewModel.MSG_EXPORT_FAILED) }
    return Result.failure(IllegalStateException("export failed"))
}
