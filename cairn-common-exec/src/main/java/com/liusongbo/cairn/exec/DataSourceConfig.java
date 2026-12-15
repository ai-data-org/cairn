package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlDialect;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/**
 * 一个可执行的数据源：连哪里、用什么方言、怎么连。
 *
 * <h2>凭据只在服务端</h2>
 *
 * <p>见 ADR-0008：调用方**不能**指定 JDBC URL、用户名、密码。
 * 否则 {@code /query} 就成了 SSRF 跳板 —— 攻击者可以让服务
 * 连他指定的任何数据库。
 *
 * <p>所以数据源在**服务启动时**按配置建立，调用方只能通过
 * 模型里的 dataset 名间接引用它。
 *
 * @param name     数据源名。与 model 里 dataset 的 source 前缀对应，
 *                 例如 source 是 {@code dw.orders} 时，数据源名可以是 {@code dw}
 * @param dialect  这个数据源用哪个方言
 * @param jdbcUrl  JDBC URL。**只在服务端配置**
 * @param username 用户名
 * @param password 密码。实现方应当从环境变量或密钥管理器取，不要写进配置文件
 */
public record DataSourceConfig(
        String name,
        SqlDialect dialect,
        String jdbcUrl,
        String username,
        String password,
        PoolSettings pool
) {

    public DataSourceConfig {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("数据源名不能为空");
        }
        if (dialect == null) {
            throw new IllegalArgumentException("数据源「" + name + "」缺方言");
        }
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("数据源「" + name + "」缺 JDBC URL");
        }
        pool = pool == null ? PoolSettings.defaults() : pool;
    }

    /** 便捷构造器：用默认池参数。 */
    public DataSourceConfig(String name, SqlDialect dialect, String jdbcUrl,
                            String username, String password, int maxPoolSize) {
        this(name, dialect, jdbcUrl, username, password,
                PoolSettings.defaults().withMaxPoolSize(maxPoolSize));
    }

    /**
     * 连接池参数。
     *
     * <h2>为什么这些要可配</h2>
     *
     * <p>一个值写死的连接池，在两种场景下都会出问题：
     *
     * <ul>
     *   <li><b>太小</b>：并发稍高就开始等连接。表现是延迟飙升，
     *       而日志里只有「超时」，看不出是池不够</li>
     *   <li><b>太大</b>：每个应用实例都开满连接，数据库侧的
     *       总连接数 = 实例数 × 池大小，很容易撞上 max_connections</li>
     * </ul>
     *
     * <p>合适的值取决于「几个应用实例 + 数据库能承受多少连接」，
     * 那不是引擎能猜的，必须由部署方配。
     *
     * @param maxPoolSize        最大连接数
     * @param minIdle            最小空闲连接数。0 表示不预建
     * @param connectionTimeoutMs 取连接的最长等待
     * @param idleTimeoutMs      空闲连接的回收时间
     * @param maxLifetimeMs      连接的最大存活时间。**必须有上限** ——
     *                           数据库重启后老连接会静默失效
     */
    public record PoolSettings(
            int maxPoolSize,
            int minIdle,
            long connectionTimeoutMs,
            long idleTimeoutMs,
            long maxLifetimeMs
    ) {
        public PoolSettings {
            if (maxPoolSize <= 0) {
                throw new IllegalArgumentException("maxPoolSize 必须为正：" + maxPoolSize);
            }
            if (minIdle < 0 || minIdle > maxPoolSize) {
                throw new IllegalArgumentException(
                        "minIdle 必须在 [0, maxPoolSize] 之间：" + minIdle);
            }
            if (connectionTimeoutMs <= 0) {
                throw new IllegalArgumentException(
                        "connectionTimeoutMs 必须为正：" + connectionTimeoutMs);
            }
            if (maxLifetimeMs > 0 && idleTimeoutMs > maxLifetimeMs) {
                // idle 比 lifetime 长的话，连接还没空闲够就被 lifetime 淘汰了 ——
                // 配置写反了，但不会报错，只会让 idle 参数形同虚设。
                throw new IllegalArgumentException(
                        "idleTimeoutMs(" + idleTimeoutMs + ") 不能大于 maxLifetimeMs("
                                + maxLifetimeMs + ")");
            }
        }

        /**
         * 默认值。
         *
         * <p>10 个连接、10 秒超时、10 分钟空闲回收、30 分钟最大存活。
         * 对单实例部署够用；多实例时要按「数据库 max_connections ÷ 实例数」下调。
         */
        public static PoolSettings defaults() {
            return new PoolSettings(10, 2, 10_000, 600_000, 1_800_000);
        }

        public PoolSettings withMaxPoolSize(int n) {
            return new PoolSettings(n, Math.min(minIdle, n), connectionTimeoutMs,
                    idleTimeoutMs, maxLifetimeMs);
        }
    }

    /**
     * 从模型里的 source 推断数据源名。
     *
     * <p>约定：{@code source} 取第一段作为数据源名（{@code dw.orders} → {@code dw}）。
     * 没有点号时用 {@code source} 本身。
     *
     * <p>这个约定是刻意的：它让模型文件本身携带「该连哪个库」的信息，
     * 而模型文件是受版本控制的、可审计的。
     */
    public static String datasourceOf(String source) {
        if (source == null || source.isBlank()) {
            return "<default>";
        }
        int dot = source.indexOf('.');
        return dot > 0 ? source.substring(0, dot) : source;
    }
}
