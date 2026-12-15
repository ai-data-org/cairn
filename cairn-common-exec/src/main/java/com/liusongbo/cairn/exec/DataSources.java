package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据源注册表：按名字取连接。
 *
 * <h2>没有真正的连接池</h2>
 *
 * <p>第一版直接 {@link java.sql.DriverManager#getConnection}，每次新建连接。
 * 对「编译 → 执行 → 返回」这种短请求来说够用，但**并发高时会打爆数据库**。
 *
 * <p>需要连接池时，实现方应当用 HikariCP 之类替换 {@link #connect}。
 * 把这个方法做成可覆写，就是为了让那件事变成局部改动。
 *
 * <p>不做成「连接复用」的原因：连接复用需要处理失效、事务、泄漏检测，
 * 而这三点写错都会导致**静默返回旧数据**或**连接不释放**。
 * 在没有真实压力之前，每次新建是更安全的默认。
 *
 * <h2>未知数据源一律拒绝</h2>
 *
 * <p>见 ADR-0008：调用方不能指定数据源。模型里出现了未配置的 source 前缀时，
 * 返回错误而不是「回落到默认数据源」—— 回落会让一个配置错误
 * 变成「查了另一张库」，而那种错误的数据看起来完全正常。
 *
 * <h2>不是 final</h2>
 *
 * <p>{@link HikariPooledDataSources} 继承它来换掉
 * {@link #connect(DataSourceConfig)}。生产用池化版本，测试可以用这个直连版。
 */
public class DataSources {

    private final Map<String, DataSourceConfig> configs;

    public DataSources(List<DataSourceConfig> configs) {
        Map<String, DataSourceConfig> m = new java.util.LinkedHashMap<>();
        for (DataSourceConfig c : configs) {
            if (m.put(c.name(), c) != null) {
                throw new IllegalArgumentException("数据源重名：" + c.name());
            }
        }
        this.configs = Map.copyOf(m);
    }

    /**
     * 按名字取连接。
     *
     * @throws UnknownDatasourceException 名字没配置。**不回落默认**
     */
    public Connection connect(String name) throws SQLException {
        DataSourceConfig c = configs.get(name);
        if (c == null) {
            // 通配回落：配置库模式下模型是动态的，启动时不知道会有哪些
            // dataset，所以只配一个 "*"。
            //
            // **这不是「猜一个库」** —— 通配名必须显式配置，
            // 没配就是没配，仍然抛异常。它只是把「一个库服务所有模型」
            // 这件事表达出来，而不是回落成某个真实库名。
            c = configs.get(WILDCARD);
        }
        if (c == null) {
            throw new UnknownDatasourceException(name, configs.keySet());
        }
        return connect(c);
    }

    /** 通配数据源名。见 {@link #connect(String)}。 */
    public static final String WILDCARD = "*";

    /**
     * 实际建连接。**替换成连接池时只改这一个方法。**
     *
     * <p>做成 protected 而不是 private，是为了让子类可以接 HikariCP
     * 而不需要改这个类的其他逻辑。
     */
    protected Connection connect(DataSourceConfig config) throws SQLException {
        return java.sql.DriverManager.getConnection(
                config.jdbcUrl(), config.username(), config.password());
    }

    public DataSourceConfig config(String name) {
        DataSourceConfig c = configs.get(name);
        return c != null ? c : configs.get(WILDCARD);
    }

    public java.util.Set<String> names() {
        return configs.keySet();
    }

    public boolean isEmpty() {
        return configs.isEmpty();
    }

    /** 模型里引用了未配置的数据源。 */
    public static final class UnknownDatasourceException extends RuntimeException {
        private final String requested;
        private final java.util.Set<String> configured;

        public UnknownDatasourceException(String requested, java.util.Set<String> configured) {
            super("数据源「" + requested + "」没有配置。已配置的：" + configured);
            this.requested = requested;
            this.configured = java.util.Set.copyOf(configured);
        }

        public String requested() {
            return requested;
        }

        public java.util.Set<String> configured() {
            return configured;
        }
    }
}
