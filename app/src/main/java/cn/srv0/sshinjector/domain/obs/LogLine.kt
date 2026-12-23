package cn.srv0.sshinjector.domain.obs

/** 应用日志条目: 时间戳在 [AppLogHub.addLog] 写入时生成 (回放/打开界面不再改写历史时间)。 */
data class LogLine(
    val timestamp: Long,
    val level: LogLevel,
    val message: String,
)
