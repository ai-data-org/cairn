package com.liusongbo.cairn.spec.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLI 的退出码契约测试。
 *
 * <p>退出码是 CI 依赖的部分。它们比输出文本更稳定,也更该被钉住 ——
 * 文本可以改措辞,退出码不能。
 */
@DisplayName("CLI")
class CairnCliTest {

    private static final String MINIMAL = path("minimal.yaml");
    private static final String TPCDS = path("tpcds_semantic_model.yaml");

    private static String path(String name) {
        // 测试资源在 classpath,但 CLI 走文件路径。用 classloader 拿到真实磁盘路径,
        // 这样测的是与生产同一条代码路径(Path.of)。
        var url = CairnCliTest.class.getClassLoader().getResource("ossie/" + name);
        if (url == null) {
            throw new IllegalStateException("找不到测试夹具:" + name);
        }
        try {
            return java.nio.file.Path.of(url.toURI()).toString();
        } catch (java.net.URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("load 成功的退出码是 0")
    void loadSucceeds() {
        assertThat(capture(() -> CairnCli.run(new String[]{"load", MINIMAL})))
                .isEqualTo(CairnCli.OK);
    }

    @Test
    @DisplayName("文件不存在时退出码是 1")
    void loadMissingFileFails() {
        assertThat(CairnCli.run(new String[]{"load", "/nonexistent/model.yaml"}))
                .isEqualTo(CairnCli.LOAD_FAILED);
    }

    @Test
    @DisplayName("lint 发现问题时退出码是 2 —— CI 靠它判断成败")
    void lintReportsIssues() {
        assertThat(CairnCli.run(new String[]{"lint", TPCDS}))
                .isEqualTo(CairnCli.LINT_FOUND_ISSUES);
    }

    @Test
    @DisplayName("没有参数时是用法错误(64),不是 1")
    void noArgsIsUsageError() {
        assertThat(CairnCli.run(new String[]{})).isEqualTo(CairnCli.USAGE);
    }

    @Test
    @DisplayName("未知命令是用法错误")
    void unknownCommandIsUsageError() {
        assertThat(CairnCli.run(new String[]{"frobnicate"})).isEqualTo(CairnCli.USAGE);
    }

    @Test
    @DisplayName("help 是成功,且不需要模型文件")
    void helpSucceeds() {
        assertThat(capture(() -> CairnCli.run(new String[]{"--help"}))).isEqualTo(CairnCli.OK);
    }

    /** 跑一次命令并吞掉它的 stdout,只关心退出码。 */
    private int capture(java.util.function.IntSupplier action) {
        PrintStream original = System.out;
        try {
            System.setOut(new PrintStream(new ByteArrayOutputStream()));
            return action.getAsInt();
        } finally {
            System.setOut(original);
        }
    }
}
