package com.liusongbo.cairn.exec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 测试连接的建连超时。
 *
 * <p>这一组存在的理由是一次真实事故：Docker daemon 停掉后容器半死 ——
 * 端口还在监听、握手包无人应答。JDBC 默认的 TCP 连接超时是无限的，
 * 于是 {@code DriverManager.getConnection} 挂了 <b>2 小时 22 分钟</b>，
 * 整个测试套件被一个根本不存在的库卡住。
 *
 * <h2>为什么需要一个黑洞服务端</h2>
 *
 * <p>用「127.0.0.1 上一个关闭的端口」验超时是**假绿**：操作系统立刻回 RST，
 * 连接瞬间失败 —— 把超时参数删掉，代码照样「通过」。
 * 那次事故的形态是「TCP 握手成功，对端沉默」，只有
 * {@link BlackholeServer} 能复现：它 accept 之后不读不写不关。
 *
 * <p>于是测试分两层：
 * <ol>
 *   <li><b>参数层</b>：断言拼出来的 URL 带了超时参数。确定、快，能直接杀掉
 *       「删掉参数」这类改动</li>
 *   <li><b>行为层</b>：对着黑洞真连一次，断言在有限时间内失败。这层会花掉
 *       几秒，但它验的是驱动**真的遵守**了参数 —— 参数名写错、单位搞错
 *       （毫秒当秒）只有它能抓到</li>
 * </ol>
 */
@DisplayName("测试连接超时")
class TargetConnectTimeoutTest {

    /** 行为层用的超时。小一点，测试才跑得快；断言给足余量。 */
    private static final int TEST_TIMEOUT_SECONDS = 2;

    /** 断言上限。留足驱动内部重试与 JVM 调度的余量，但远小于「无限」。 */
    private static final int RESULT_LIMIT_SECONDS = 25;

    private BlackholeServer blackhole;

    @BeforeEach
    void startBlackhole() throws Exception {
        blackhole = new BlackholeServer();
    }

    @AfterEach
    void stopBlackhole() throws Exception {
        blackhole.close();
    }

    // ── 参数层 ──

    @Test
    @DisplayName("MySQL 的 URL 加的是毫秒 connectTimeout 与 socketTimeout")
    void mysqlParams() {
        String url = Target.withTimeoutParams("jdbc:mysql://db:3306/x", 5, 30);

        assertThat(url).contains("connectTimeout=5000").contains("socketTimeout=30000");
    }

    @Test
    @DisplayName("PostgreSQL 的 URL 加的是秒 connectTimeout，外加 socketTimeout")
    void postgresParams() {
        // PG 的 connectTimeout 只管 TCP 建连；握手读要 socketTimeout 兜底。
        // 两个都必须在 —— 少一个就是「连得上但会挂死」。
        String url = Target.withTimeoutParams("jdbc:postgresql://db:5432/x", 5, 30);

        assertThat(url).contains("connectTimeout=5").contains("socketTimeout=30");
    }

    @Test
    @DisplayName("已有查询参数的 URL 用 & 追加，不会拼出两个 ?")
    void appendsToExistingQuery() {
        String url = Target.withTimeoutParams(
                "jdbc:mysql://db:3306/x?a=1&b=2", 5, 30);

        assertThat(url).startsWith("jdbc:mysql://db:3306/x?a=1&b=2&")
                .doesNotContain("?&")
                .doesNotContain("&&");
    }

    // ── 行为层 ──

    @Test
    @DisplayName("MySQL：对端 accept 后沉默，连接在有限时间内失败")
    void mysqlFailsFast() throws Exception {
        assertFailsFast("jdbc:mysql://127.0.0.1:" + blackhole.port() + "/x");
    }

    @Test
    @DisplayName("PostgreSQL：对端 accept 后沉默，连接在有限时间内失败")
    void postgresFailsFast() throws Exception {
        assertFailsFast("jdbc:postgresql://127.0.0.1:" + blackhole.port() + "/x");
    }

    /**
     * 对黑洞发一次连接，断言它在 {@link #RESULT_LIMIT_SECONDS} 内失败。
     *
     * <p>两个断言缺一不可：
     * <ul>
     *   <li>必须**真的抛异常**。若连接「成功」了，说明黑洞没起作用，
     *       这条测试什么也没验到</li>
     *   <li>必须在有限时间内。默认的无限超时会让这里挂到 CI 超时</li>
     * </ul>
     *
     * <p>还断言黑洞确实 accepted 过 —— 否则「很快失败」可能只是端口没连上
     * （连一个关闭的端口同样快），那又回到了假绿。
     *
     * <h2>为什么连接跑在另一个线程上</h2>
     *
     * <p>直觉写法是「主线程直接 connect，计时」。但超时参数一旦被删掉，
     * 主线程就会**永久阻塞** —— 测试不会失败，只会把 CI 挂住，
     * 最后以一个莫名的 job 超时收场。变异测试实测过：去掉参数后
     * 两分钟内毫无反应。挂住比失败更难查。
     *
     * <p>所以连接放进守护线程，主线程只等 {@link #RESULT_LIMIT_SECONDS}：
     * 超时参数坏了，这里是一个**明确的断言失败**，而不是一次卡死。
     * 守护线程即便还在阻塞也不会阻止 JVM 退出。
     */
    private void assertFailsFast(String url) throws Exception {
        var result = new java.util.concurrent.atomic.AtomicReference<Object>();
        var done = new java.util.concurrent.CountDownLatch(1);

        Thread attempt = new Thread(() -> {
            try {
                Target.connectWithTimeouts(url, "u", "p",
                        TEST_TIMEOUT_SECONDS, TEST_TIMEOUT_SECONDS).close();
                result.set("CONNECTED");
            } catch (Exception expected) {
                result.set(expected);
            } finally {
                done.countDown();
            }
        }, "timeout-probe");
        attempt.setDaemon(true);

        long start = System.nanoTime();
        attempt.start();
        boolean finished = done.await(RESULT_LIMIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;

        assertThat(finished)
                .as("建连必须在 %d 秒内结束。超时参数缺失时这里会一直卡住 —— "
                        + "那正是要找的回归", RESULT_LIMIT_SECONDS)
                .isTrue();
        assertThat(blackhole.accepted())
                .as("黑洞必须先 accept —— 否则测的是「连不上」，不是「连上了不说话」")
                .isGreaterThan(0);
        assertThat(result.get())
                .as("对端沉默时必须抛异常，而不是连上。挂了 %d 秒", seconds)
                .isInstanceOf(Exception.class);
    }
}
