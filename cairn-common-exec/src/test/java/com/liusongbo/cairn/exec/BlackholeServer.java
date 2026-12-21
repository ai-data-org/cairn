package com.liusongbo.cairn.exec;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 黑洞服务端：接受 TCP 连接，但**永远不发一个字节，也不关闭**。
 *
 * <p>它复现的是那类真实故障 —— Docker daemon 停了之后容器半死：
 * 端口还在监听（内核照常完成三次握手），进程却不处理任何请求。
 * 这正是 JDBC 默认无限超时会把测试套件挂几个小时的状态。
 *
 * <p>为什么不直接用「关着的端口」或「不可路由的 IP」：两者都会让
 * 操作系统立刻回 RST / 报路由不可达，建连瞬间失败 —— 把超时参数
 * 从代码里删掉，测试依然绿。那等于没测。只有「握手成功、对端沉默」
 * 才会逼驱动走到 {@code connectTimeout} / {@code socketTimeout} 那条路。
 *
 * <p>端口用 0 让系统分配，避免与其他测试或本机服务冲突。
 * 由测试负责 {@link #close()}，关闭时把握在手里的连接一并断掉，
 * 不给进程留悬挂的 socket。
 */
final class BlackholeServer implements AutoCloseable {

    private final ServerSocket server;
    /** 已经 accept 但故意不处理的连接。留着它们，就是对端「沉默」的来源。 */
    private final List<Socket> held = new CopyOnWriteArrayList<>();
    private final Thread acceptor;
    private volatile boolean closed;

    BlackholeServer() throws IOException {
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        this.acceptor = new Thread(this::acceptLoop, "blackhole-acceptor");
        this.acceptor.setDaemon(true);
        this.acceptor.start();
    }

    /** 实际监听端口。测试用它拼 JDBC URL。 */
    int port() {
        return server.getLocalPort();
    }

    /**
     * 已被接受的连接数。
     *
     * <p>测试断言它 &gt; 0 —— 否则「连接很快失败」可能只是根本没连上
     * （例如端口写错），超时参数有没有都无所谓，测试就白跑了。
     */
    int accepted() {
        return held.size();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                Socket s = server.accept();
                s.setTcpNoDelay(true);
                held.add(s);
                // 不读、不写、不关 —— 沉默本身就是被测对象
            } catch (IOException e) {
                return;
            }
        }
    }

    @Override
    public void close() throws IOException {
        closed = true;
        for (Socket s : held) {
            try {
                s.close();
            } catch (IOException ignored) {
                // 关闭阶段失败无所谓，进程要退出了
            }
        }
        server.close();
        acceptor.interrupt();
    }
}
