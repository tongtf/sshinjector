package cn.srv0.sshinjector.domain.vpn

import java.net.InetAddress
import java.nio.ByteBuffer

/**
 * CIDR 网段路由：表示一个 IP 网络前缀，用于判断目标 IP 是否落在该网段内（bypass 决策）。
 *
 * 纯值对象 + 纯函数，无 Android / 协程依赖，可独立单测。从 [cn.srv0.sshinjector.domain.usecase.VpnController]
 * 抽出，使 CIDR 匹配算法脱离 VPN 控制器这一 God Object 并可被直接测试。
 *
 * 构造时校验 [prefixLength] 落在该地址族的 `0..32` (IPv4) / `0..128` (IPv6) 内, 越界抛
 * [IllegalArgumentException] —— [matches] / [matchesRaw] 都按前缀长度直接索引地址字节,
 * 手工构造的越界值会在匹配时越界读。
 */
data class CidrRoute(
    val network: InetAddress,
    val prefixLength: Int,
) {
    /**
     * 预编译的网段字节。数据面热路径会对**每条**排除路由取一次 —— 构造时取一次即可,
     * 避免每包重复访问 [InetAddress] 并复制。
     *
     * **必须 `copyOf()`**: 直接持有 `network.address` 会与 [InetAddress] 共享同一个可变
     * ByteArray, 任何持有者改写它都会静默改掉匹配语义 ([matches] / [matchesRaw] 都读它)。
     * 放在类体内 (而非构造参数) 以免影响 data class 的 equals/hashCode 语义。
     */
    val networkBytes: ByteArray = network.address.copyOf()

    init {
        val maxPrefix = networkBytes.size * 8
        require(prefixLength in 0..maxPrefix) {
            "prefixLength $prefixLength out of range 0..$maxPrefix for ${networkBytes.size}-byte address"
        }
    }

    companion object {
        /**
         * 解析 "a.b.c.d/prefix"（IPv4）或 "2400::/prefix"（IPv6）。
         * 格式非法或 prefix 越界（IPv4 > 32 / IPv6 > 128）返回 null。
         */
        fun parse(cidr: String): CidrRoute? {
            return try {
                val parts = cidr.split("/")
                if (parts.size != 2) return null
                val ip = InetAddress.getByName(parts[0])
                val prefix = parts[1].toIntOrNull() ?: return null
                val maxPrefix = if (ip.address.size == 4) 32 else 128
                if (prefix !in 0..maxPrefix) return null
                CidrRoute(ip, prefix)
            } catch (_: Exception) {
                null
            }
        }

        /** 判断 [ip] 是否落在 [route] 网段内；IPv4/IPv6 跨族（字节长度不同）返回 false。 */
        fun matches(
            ip: InetAddress,
            route: CidrRoute,
        ): Boolean {
            val ipBytes = ip.address
            val netBytes = route.networkBytes
            if (ipBytes.size != netBytes.size) return false

            val prefixLen = route.prefixLength
            val fullBytes = prefixLen / 8
            val remainingBits = prefixLen % 8

            for (i in 0 until fullBytes) {
                if (ipBytes[i] != netBytes[i]) return false
            }
            if (remainingBits > 0) {
                val mask = (0xFF shl (8 - remainingBits))
                if ((ipBytes[fullBytes].toInt() and mask) != (netBytes[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }

        /**
         * [matches] 的**零分配**版本: 直接用报文缓冲区里 [ipOffset] 处的地址字节做前缀匹配。
         *
         * 数据面热路径专用 —— 旧写法要为每个包构造 `InetAddress` (等价于 `extractDstIp`),
         * 再对每条路由克隆 `InetAddress.address`。语义与 [matches] 逐位一致, 由
         * `CidrRouteTest` 的等价性矩阵锁定; 缓冲区不足或偏移/长度非法 (含会溢出的极大偏移) 时
         * 返回 false (调用方已按 IP 头定界)。
         *
         * **[ipSize] 必须传**: [matches] 靠"两边字节长度不等"拒绝跨族匹配, 而这里没有
         * `InetAddress` 可比较 —— 漏掉长度检查会让 `0.0.0.0/0` (prefixLen=0 → 全字节循环 0 次)
         * 直接命中任意 IPv6 包, 把 IPv6 流量误判成"排除路由直连"。
         *
         * @param buffer 报文缓冲区 (只读绝对下标, 不动 position/limit)
         * @param ipOffset 待匹配地址在 buffer 里的**绝对**起始下标
         * @param ipSize 待匹配地址的字节数 (IPv4 = 4, IPv6 = 16)
         */
        fun matchesRaw(
            buffer: ByteBuffer,
            ipOffset: Int,
            ipSize: Int,
            route: CidrRoute,
        ): Boolean {
            val netBytes = route.networkBytes
            if (ipSize != netBytes.size) return false
            // 不能写成 ipOffset + ipSize > limit: 极大正偏移会整型溢出成负数而被放行,
            // 随后 buffer.get(ipOffset) 抛 IndexOutOfBoundsException。减法形式无溢出。
            if (ipOffset < 0 || ipSize < 0 || ipOffset > buffer.limit() - ipSize) return false

            val prefixLen = route.prefixLength
            val fullBytes = prefixLen / 8
            val remainingBits = prefixLen % 8

            for (i in 0 until fullBytes) {
                if (buffer.get(ipOffset + i) != netBytes[i]) return false
            }
            if (remainingBits > 0) {
                val mask = (0xFF shl (8 - remainingBits))
                if ((buffer.get(ipOffset + fullBytes).toInt() and mask) != (netBytes[fullBytes].toInt() and mask)) {
                    return false
                }
            }
            return true
        }
    }
}
