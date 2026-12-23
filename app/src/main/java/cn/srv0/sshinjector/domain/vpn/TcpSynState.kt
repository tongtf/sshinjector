package cn.srv0.sshinjector.domain.vpn

/**
 * SYN 路径的状态迁移 (首包与同五元组重建两处共用): 只有尚未关闭的连接才置
 * [TcpConnection.TcpState.SynSent]。
 *
 * 必须与 [TcpStateMachine.closeTcpConnection] 的"置 Closed"同持 `conn` 监视器:
 * [TcpStateMachine.createTcpConnection] 一入表, 并发的客户端 RST / 会话 `reset()` 就可能把这条
 * 连接关闭。不持锁的裸赋值 `conn.state = SynSent` 会把 `Closed` 覆写回去, 之后
 * [TcpStateMachine.markEstablished] 的 Closed 复查就被绕开 —— 已关闭的连接"复活": 置
 * Established、占用分类配额/假 IP, 并把整段握手跑在一条已从连接表摘除的对象上。
 *
 * @return true = 已置 SynSent, 调用方继续建连; false = 连接已关闭, 调用方必须丢弃该 SYN
 *   (不回包、不启动协程) —— `Closed` 是终态。
 */
internal fun markSynSent(conn: TcpConnection): Boolean =
    synchronized(conn) {
        if (conn.state == TcpConnection.TcpState.Closed) {
            false
        } else {
            conn.state = TcpConnection.TcpState.SynSent
            true
        }
    }
