package cn.srv0.sshinjector.domain.obs

/**
 * 应用内日志级别 (排障主要靠应用内日志 — 机器无 adb, logcat 看不到)。
 * 详见 AGENTS.md「应用内日志级别规范」。
 *
 * 本枚举属于领域观测模型 (不放 `ui.viewmodel`): domain 层要写应用日志, 不能反向依赖 UI。
 * UI chip 的本地化标签映射在 `ui/viewmodel/LogLevelLabels.kt` (`LogLevel.labelRes()`);
 * **`.name` 仍是机器口径** (日志行前缀与导出文件里的 `[WARNING]` 等) —— 两者不能互相替代,
 * 否则导出证据的级别标识会随语言漂移。
 */
enum class LogLevel {
    INFO,
    DEBUG,
    SUCCESS,
    ERROR,
    WARNING,
}
