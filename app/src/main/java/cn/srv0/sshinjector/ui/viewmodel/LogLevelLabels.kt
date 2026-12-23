package cn.srv0.sshinjector.ui.viewmodel

import androidx.annotation.StringRes
import cn.srv0.sshinjector.R
import cn.srv0.sshinjector.domain.obs.LogLevel

/**
 * 日志级别的 UI 标签映射。
 *
 * 级别枚举本身在 `domain.obs` (domain 要写日志, 不能依赖 `R` / UI 层); 本地化文案属于 UI 关注点,
 * 放在这里并保留逐枚举 `when` (新增级别会被编译器强制补齐, 与 `MainViewModelFormatTest` 的
 * `HealthStep`/`ConnectStage` 映射校验同风格)。
 */
@StringRes
fun LogLevel.labelRes(): Int =
    when (this) {
        LogLevel.INFO -> R.string.log_level_info
        LogLevel.DEBUG -> R.string.log_level_debug
        LogLevel.SUCCESS -> R.string.log_level_success
        LogLevel.ERROR -> R.string.log_level_error
        LogLevel.WARNING -> R.string.log_level_warning
    }
