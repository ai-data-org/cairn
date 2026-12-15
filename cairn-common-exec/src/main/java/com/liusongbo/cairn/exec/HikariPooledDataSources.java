package com.liusongbo.cairn.exec;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * 带连接池的 {@link DataSources}。
 *
 * <h2>为什么要有这个类</h2>
 *
 * <p>{@link DataSources} 的默认实现每次 {@code DriverManager.getConnection}，
 * 对「编译 → 执行 → 返回」的短请求够用，但**并发一高就打爆数据库**：
 * 每次请求新建一条连接，数据库那边看到的是连接数随并发线性增长。
 *
 * <h2>池的生命周期跟着服务走</h2>
 *
 * <p>{@link #close()} 会关掉所有池。**必须调用** —— 不关的话
 * JVM 退出前那些连接还挂在数据库上，直到被服务端超时踢掉。
 * {@code cairn serve} 挂了会漏连接，重启后数据库的连接数会翻倍。
 *
 * <h2>为什么用 HikariCP 而不是自己写</h2>
 *
 * <p>连接池的正确性（失效检测、泄漏回收、超时淘汰）比看上去难得多。
 * 写错的表现是**静默返回旧连接上的数据**或**连接不释放**，
 * 两者都极难排查。而这个类要做的只是「把配置翻译成 Hikari 的配置」。
 */
public final class HikariPooledDataSources extends DataSources implements AutoCloseable {

    private final Map<String, HikariDataSource> pools;

    public HikariPooledDataSources(List<DataSourceConfig> configs) {
        super(configs);
        Map<String, HikariDataSource> pools = new java.util.LinkedHashMap<>();
        try {
            for (DataSourceConfig c : configs) {
                pools.put(c.name(), new HikariDataSource(toHikari(c)));
            }
        } catch (RuntimeException e) {
            // 建池失败时把已经建好的关掉 —— 否则它们会一直挂着
            pools.values().forEach(HikariDataSource::close);
            throw e;
        }
        this.pools = Map.copyOf(pools);
    }

    private static HikariConfig toHikari(DataSourceConfig c) {
        HikariConfig h = new HikariConfig();
        h.setPoolName("cairn-" + c.name());
        h.setJdbcUrl(c.jdbcUrl());
        h.setUsername(c.username());
        h.setPassword(c.password());
        // 参数全部来自配置，不再写死。原因见 DataSourceConfig.PoolSettings。
        var ps = c.pool();
        h.setMaximumPoolSize(ps.maxPoolSize());
        h.setMinimumIdle(ps.minIdle());
        h.setConnectionTimeout(ps.connectionTimeoutMs());
        h.setIdleTimeout(ps.idleTimeoutMs());
        h.setMaxLifetime(ps.maxLifetimeMs());
        h.setInitializationFailTimeout(-1);
        return h;
    }

    @Override
    protected Connection connect(DataSourceConfig config) throws SQLException {
        HikariDataSource pool = pools.get(config.name());
        if (pool == null) {
            throw new DataSources.UnknownDatasourceException(config.name(), pools.keySet());
        }
        return pool.getConnection();
    }

    /** 关闭全部池。服务停止时必须调用。 */
    @Override
    public void close() {
        pools.values().forEach(HikariDataSource::close);
    }

    /** 池的运行时统计，用于健康检查。 */
    public Map<String, PoolStats> stats() {
        Map<String, PoolStats> out = new java.util.LinkedHashMap<>();
        pools.forEach((name, p) -> {
            var mx = p.getHikariPoolMXBean();
            out.put(name, new PoolStats(
                    mx == null ? 0 : mx.getActiveConnections(),
                    mx == null ? 0 : mx.getIdleConnections(),
                    mx == null ? 0 : mx.getTotalConnections(),
                    mx == null ? 0 : mx.getThreadsAwaitingConnection()));
        });
        return out;
    }

    /**
     * 直接建一个 {@link javax.sql.DataSource}，不经过 DataSources 注册表。
     *
     * <p>审计库用它 —— 审计只有一个库，不需要注册表那层间接。
     * 但**必须同样池化**：审计是同步写的（ADR-0009），
     * 持有一条连接会让并发写串行化，而连接断了就永久失效。
     *
     * @param poolName 池名，出现在 Hikari 的日志里，便于排查
     */
    public static HikariDataSource pooled(String poolName, String jdbcUrl,
                                          String username, String password,
                                          DataSourceConfig.PoolSettings settings) {
        HikariConfig h = new HikariConfig();
        h.setPoolName(poolName);
        h.setJdbcUrl(jdbcUrl);
        h.setUsername(username);
        h.setPassword(password);
        h.setMaximumPoolSize(settings.maxPoolSize());
        h.setMinimumIdle(settings.minIdle());
        h.setConnectionTimeout(settings.connectionTimeoutMs());
        h.setIdleTimeout(settings.idleTimeoutMs());
        h.setMaxLifetime(settings.maxLifetimeMs());
        // 启动时不验证（快），取连接时验证（正确）
        h.setInitializationFailTimeout(-1);
        return new HikariDataSource(h);
    }

    /** 池的运行时状态。 */
    public record PoolStats(int active, int idle, int total, int waiting) {
        /** 是否已经有人开始等连接 —— 说明池可能不够大。 */
        public boolean contended() {
            return waiting > 0;
        }
    }
}
