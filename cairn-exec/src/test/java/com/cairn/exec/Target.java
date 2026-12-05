package com.cairn.exec;

import com.cairn.spec.emit.SqlDialect;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 差分测试的目标库：方言 + 连接方式 + 是否可用。
 *
 * <p>把「跑哪个库」抽成一个值，测试就用参数化跑一遍同一套断言。
 *
 * <h2>为什么不写成两个测试类</h2>
 *
 * <p>试过：用基类 + {@code @Nested}，子类各继承一份。
 * 结果 {@code @Nested} 内部类不继承到子类 —— 基类自己的 9 个用例跑了，
 * 两个子类各跑 0 个。测试报告看着「绿」，实际什么都没验。
 *
 * <p>参数化没有这个问题：断言只有一份，目标库是参数。
 * 加第三个库（Doris）只需要加一个枚举值。
 */
public record Target(String label, SqlDialect dialect, Connector connector, boolean available) {

    /** 开连接。返回的连接由测试负责关闭。 */
    @FunctionalInterface
    public interface Connector {
        Connection open() throws SQLException;
    }

    // ── 内置目标 ──

    public static Target mysql() {
        String url = System.getProperty("cairn.test.mysql.jdbc",
                "jdbc:mysql://127.0.0.1:3306/chatdata_eval?allowPublicKeyRetrieval=true&useSSL=false");
        String user = System.getProperty("cairn.test.mysql.user", "root");
        String pass = System.getProperty("cairn.test.mysql.password", "root");
        return new Target("MySQL", SqlDialect.MYSQL,
                () -> java.sql.DriverManager.getConnection(url, user, pass),
                probe("MySQL", url, user, pass));
    }

    public static Target postgresql() {
        String url = System.getProperty("cairn.test.pg.jdbc",
                "jdbc:postgresql://127.0.0.1:5433/postgres");
        String user = System.getProperty("cairn.test.pg.user", "postgres");
        String pass = System.getProperty("cairn.test.pg.password", "postgres");
        return new Target("PostgreSQL", SqlDialect.POSTGRESQL,
                () -> java.sql.DriverManager.getConnection(url, user, pass),
                probe("PostgreSQL", url, user, pass));
    }

    /**
     * 探测可用性。连不上就打印原因并返回 false —— 由测试用 {@code assumeTrue} 跳过。
     *
     * <p>不抛异常:一个库没起，不该让另一个库的测试也跑不了。
     */
    private static boolean probe(String label, String url, String user, String pass) {
        try (Connection c = java.sql.DriverManager.getConnection(url, user, pass)) {
            return c.isValid(2);
        } catch (SQLException e) {
            System.err.println("[差分测试跳过 · " + label + "] 连不上 " + url + ":" + e.getMessage());
            return false;
        }
    }

    /** 全部内置目标。加新库只改这里。 */
    public static Target[] all() {
        return new Target[]{mysql(), postgresql()};
    }
}
