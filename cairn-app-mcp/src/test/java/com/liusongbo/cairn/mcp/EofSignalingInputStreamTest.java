package com.liusongbo.cairn.mcp;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link Main.EofSignalingInputStream}：把 stdin 的 EOF 变成可等待的信号。
 *
 * <h2>为什么这个东西值得测</h2>
 *
 * <p>它守着「客户端断开后服务端要退出」这条行为。写错的表现是
 * <b>客户端关了，服务端进程还挂着</b> —— 每连一次泄漏一个进程。
 * 在 Claude Desktop 那种反复重连的场景里，一天就能把机器挂满。
 */
@DisplayName("stdin EOF 信号")
class EofSignalingInputStreamTest {

    @Test
    @DisplayName("读到 EOF 后放行等待者")
    void signalsOnEof() throws Exception {
        var in = new Main.EofSignalingInputStream(
                new ByteArrayInputStream(new byte[0]));

        assertThat(in.read()).isEqualTo(-1);
        assertThat(in.eofSeen()).isTrue();
        assertThat(in.awaitEof(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("读完所有字节后，下一次 read 返回 -1 才触发（不是提前触发）")
    void signalsOnlyAtEof() throws Exception {
        var in = new Main.EofSignalingInputStream(
                new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)));

        assertThat(in.read()).isEqualTo('a');
        assertThat(in.eofSeen()).isFalse();

        assertThat(in.read()).isEqualTo('b');
        assertThat(in.read()).isEqualTo('c');
        assertThat(in.eofSeen()).isFalse();

        assertThat(in.read()).isEqualTo(-1);
        assertThat(in.eofSeen()).isTrue();
    }

    @Test
    @DisplayName("批量 read 到 EOF 同样触发")
    void signalsOnBulkEof() throws Exception {
        var in = new Main.EofSignalingInputStream(
                new ByteArrayInputStream("xy".getBytes(StandardCharsets.UTF_8)));
        var buf = new byte[8];

        assertThat(in.read(buf, 0, buf.length)).isEqualTo(2);
        assertThat(in.eofSeen()).isFalse();
        assertThat(in.read(buf, 0, buf.length)).isEqualTo(-1);
        assertThat(in.eofSeen()).isTrue();
    }

    @Test
    @DisplayName("超时返回 false —— 让调用方自己决定怎么办，而不是无限等")
    void timeoutReturnsFalse() throws Exception {
        // 一个永远不 EOF 的流
        var neverEnds = new InputStream() {
            @Override
            public int read() {
                return 0;
            }
        };
        var in = new Main.EofSignalingInputStream(neverEnds);

        assertThat(in.awaitEof(50, TimeUnit.MILLISECONDS)).isFalse();
    }

    @Test
    @DisplayName("等待者能被另一个线程的 EOF 唤醒")
    void wakesWaiterFromAnotherThread() throws Exception {
        var pipe = new java.io.PipedInputStream();
        var writer = new java.io.PipedOutputStream(pipe);
        var in = new Main.EofSignalingInputStream(pipe);
        var reached = new CountDownLatch(1);
        var failed = new AtomicBoolean(false);

        Thread waiter = new Thread(() -> {
            try {
                reached.countDown();
                if (!in.awaitEof(5, TimeUnit.SECONDS)) {
                    failed.set(true);
                }
            } catch (InterruptedException e) {
                failed.set(true);
                Thread.currentThread().interrupt();
            }
        });
        waiter.start();
        reached.await();

        // 关闭写端 → 读端读到 EOF
        writer.close();

        // 读线程驱动 EOF 检测
        Thread reader = new Thread(() -> {
            try {
                in.read();
            } catch (IOException ignored) {
                // 关闭时可能抛异常，那也算结束
                in.eofSeen();
            }
        });
        reader.start();

        waiter.join(10_000);
        reader.join(10_000);
        assertThat(failed).isFalse();
    }
}
