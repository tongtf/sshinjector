package cn.srv0.sshinjector.ui.screen.server

/**
 * 服务器表单输入校验。每个校验函数返回第一个错误，null 表示通过。
 * 校验规则同时服务于 ServerWizardViewModel（请求参数边界）与 ServerEditScreen（输入框）。
 */
enum class ServerFormError {
    NAME_REQUIRED,
    NAME_TOO_LONG,
    HOST_REQUIRED,
    HOST_INVALID,
    PORT_RANGE,
    SOCKS_PORT_RANGE,
    MTU_RANGE,
    KEEPALIVE_RANGE,
    USERNAME_REQUIRED,
    USERNAME_INVALID,
    KEY_REQUIRED,
}

object ServerFormValidator {
    const val MAX_NAME_LENGTH = 64
    const val MAX_HOST_LENGTH = 253
    const val MAX_USERNAME_LENGTH = 64
    const val PORT_MIN = 1
    const val PORT_MAX = 65535
    const val SOCKS_PORT_MIN = 1024
    const val SOCKS_PORT_MAX = 65535
    const val MTU_MIN = 576
    const val MTU_MAX = 1500
    const val KEEPALIVE_MIN = 0
    const val KEEPALIVE_MAX = 3600

    private val HOSTNAME_REGEX =
        Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]*[a-zA-Z0-9])?)*$")
    private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    private val ILLEGAL_CHARS = Regex("[\\s\\p{Cntrl}]")

    /**
     * 名称是用户可见的展示标签, 允许内部普通空格 ("我的 VPS"), 所以不能直接复用
     * [ILLEGAL_CHARS] (它把空白也视为非法)。只拒绝换行/制表符等控制字符与 Unicode
     * 行分隔符: 它们会破坏列表与导出的日志排版, 且 `trim()` 只去首尾、去不掉内部换行。
     */
    private val NAME_ILLEGAL_CHARS = Regex("[\\p{Cntrl}\\p{Zl}\\p{Zp}]")

    /**
     * 名称校验: 先 `trim()` 再判空/长度 —— 原始 state 可能带首尾空白 (" name "),
     * 编辑页/向导保存的都是 trim 后的值, 不 trim 会与落库值口径不一致
     * ("a".repeat(64) + " " 会被误判超长)。校验错误沿用既有名称错误资源
     * (向导只处理 NAME_REQUIRED/NAME_TOO_LONG, 新增错误码会被静默放过)。
     */
    fun nameError(name: String): ServerFormError? {
        val n = name.trim()
        if (n.isEmpty()) return ServerFormError.NAME_REQUIRED
        if (n.length > MAX_NAME_LENGTH || NAME_ILLEGAL_CHARS.containsMatchIn(n)) {
            return ServerFormError.NAME_TOO_LONG
        }
        return null
    }

    fun hostError(host: String): ServerFormError? {
        val h = host.trim()
        if (h.isEmpty()) return ServerFormError.HOST_REQUIRED
        if (h.length > MAX_HOST_LENGTH || ILLEGAL_CHARS.containsMatchIn(h)) return ServerFormError.HOST_INVALID
        val valid =
            when {
                h.contains(':') -> isValidIpv6(h)
                IPV4_REGEX.matches(h) -> h.split('.').all { it.toInt() in 0..255 }
                else -> HOSTNAME_REGEX.matches(h)
            }
        return if (valid) null else ServerFormError.HOST_INVALID
    }

    /**
     * 用 InetAddress 严格解析 IPv6 (含 zone id), 仅接受纯 IPv6 字面量。
     * 比宽松正则更能拦截超段数/非法字符等畸形地址。
     */
    private fun isValidIpv6(candidate: String): Boolean {
        val zoneFree = candidate.substringBefore('%')
        return try {
            val addr = java.net.InetAddress.getByName(zoneFree)
            addr is java.net.Inet6Address
        } catch (_: Exception) {
            false
        }
    }

    fun portError(text: String): ServerFormError? {
        val p = text.toIntOrNull() ?: return ServerFormError.PORT_RANGE
        return if (p in PORT_MIN..PORT_MAX) null else ServerFormError.PORT_RANGE
    }

    fun socksPortError(text: String): ServerFormError? {
        val p = text.toIntOrNull() ?: return ServerFormError.SOCKS_PORT_RANGE
        return if (p in SOCKS_PORT_MIN..SOCKS_PORT_MAX) null else ServerFormError.SOCKS_PORT_RANGE
    }

    fun mtuError(text: String): ServerFormError? {
        val v = text.toIntOrNull() ?: return ServerFormError.MTU_RANGE
        return if (v in MTU_MIN..MTU_MAX) null else ServerFormError.MTU_RANGE
    }

    fun keepAliveError(text: String): ServerFormError? {
        val v = text.toIntOrNull() ?: return ServerFormError.KEEPALIVE_RANGE
        return if (v in KEEPALIVE_MIN..KEEPALIVE_MAX) null else ServerFormError.KEEPALIVE_RANGE
    }

    fun usernameError(username: String): ServerFormError? {
        if (username.isBlank()) return ServerFormError.USERNAME_REQUIRED
        if (username.length > MAX_USERNAME_LENGTH || ILLEGAL_CHARS.containsMatchIn(username)) {
            return ServerFormError.USERNAME_INVALID
        }
        return null
    }

    /**
     * 密钥别名校验 (T-17)。编辑页/向导都只支持密钥登录, 别名为空的服务器保存后
     * 必然连不上 (JSch 拿不到 identity), 所以保存前必须拦住。
     */
    fun keyAliasError(keyAlias: String?): ServerFormError? {
        if (keyAlias.isNullOrBlank()) return ServerFormError.KEY_REQUIRED
        return null
    }
}
