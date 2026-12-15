package com.liusongbo.cairn.web.config;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 数据源注册：把「连哪里」从环境变量搬进配置库。
 *
 * <h2>为什么需要它</h2>
 *
 * <p>此前换一个环境就要改启动命令里的 {@code CAIRN_JDBC_URL}，
 * 而那个值还带着密码。运维改一次就要重启一次，且密码会进 shell 历史。
 * 注册表把 URL / 用户名 / 方言存进库，密码仍然从环境变量取 ——
 * **密码不落库**，见下。
 *
 * <h2>密码为什么不存库</h2>
 *
 * <p>配置库是一个普通 MySQL 库。把业务库密码明文存进去，等于
 * 把「能读配置库」升级成「能读所有业务库」—— 而那正是审计表
 * 刻意分库要避免的那类提权（ADR-0009 的另一面）。
 *
 * <p>所以这里的规则是：
 *
 * <ul>
 *   <li>URL / 用户名 / 方言：存库，界面可改</li>
 *   <li>密码：**只从环境变量读**。命名约定 {@code CAIRN_DS_<NAME>_PASSWORD}，
 *       大写、非字母数字换成下划线。例如数据源 {@code dw} 的密码来自
 *       {@code CAIRN_DS_DW_PASSWORD}</li>
 * </ul>
 *
 * <p>界面上会明确写「密码来自环境变量」，并在保存时校验那个变量存在 ——
 * 否则用户会存一个永远连不上的数据源，而错误信息看起来像网络问题。
 */
public final class DataSourceStore {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(DataSourceStore.class);

    private final Connection conn;

    public DataSourceStore(Connection conn) {
        this.conn = conn;
    }

    /**
     * 一个已注册的数据源。
     *
     * <p>{@code passwordEnv} 是**环境变量名**而不是密码本身 ——
     * 这个 record 会被序列化进 HTTP 响应，绝不能带密码。
     */
    public record Entry(
            long id,
            String name,
            String jdbcUrl,
            String username,
            String dialect,
            String passwordEnv,
            String description,
            int rev,
            String updatedBy
    ) {
    }

    /** 连接测试的结果。 */
    public record TestResult(
            boolean ok,
            long elapsedMs,
            String product,
            String message
    ) {
    }

    public List<Entry> list() throws SQLException {
        List<Entry> out = new ArrayList<>();
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT id, name, jdbc_url, username, dialect, password_env,
                            description, rev, updated_by
                     FROM cairn_datasource
                     WHERE deleted_at IS NULL
                     ORDER BY name
                     """)) {
            while (rs.next()) {
                out.add(map(rs));
            }
        }
        return out;
    }

    public Entry byName(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, name, jdbc_url, username, dialect, password_env,
                       description, rev, updated_by
                FROM cairn_datasource
                WHERE name = ? AND deleted_at IS NULL
                """)) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? map(rs) : null;
            }
        }
    }

    /**
     * 新增。名字重复时抛 {@link IllegalArgumentException}。
     *
     * <p>名字直接决定环境变量名，所以必须能安全地拼进去 ——
     * 只允许字母、数字、下划线、短横。
     */
    public long create(String name, String jdbcUrl, String username, String dialect,
                       String description, String by) throws SQLException {
        validateName(name);
        if (byName(name) != null) {
            throw new IllegalArgumentException("数据源「" + name + "」已存在");
        }
        // 有一个**已软删**的同名记录时复活它，而不是插入新行 ——
        // 唯一索引挡着，直接 INSERT 会 500。而「删掉再登记同名」
        // 是很常见的操作（比如先删了想改 URL）。
        Long deletedId = deletedIdOf(name);
        if (deletedId != null) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE cairn_datasource
                    SET jdbc_url = ?, username = ?, dialect = ?, password_env = ?,
                        description = ?, rev = rev + 1, updated_by = ?,
                        deleted_at = NULL
                    WHERE id = ?
                    """)) {
                ps.setString(1, jdbcUrl);
                ps.setString(2, username);
                ps.setString(3, dialect);
                ps.setString(4, passwordEnvName(name));
                ps.setString(5, description);
                ps.setString(6, by);
                ps.setLong(7, deletedId);
                ps.executeUpdate();
            }
            return deletedId;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_datasource
                  (name, jdbc_url, username, dialect, password_env, description, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, jdbcUrl);
            ps.setString(3, username);
            ps.setString(4, dialect);
            ps.setString(5, passwordEnvName(name));
            ps.setString(6, description);
            ps.setString(7, by);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : -1;
            }
        }
    }

    /**
     * 改。乐观锁。
     *
     * <p>改名字时环境变量名也跟着变 —— 这是最容易踩的坑：
     * 用户改了名字，密码环境变量却还是旧的，于是连不上。
     * 所以返回值里带上新的环境变量名，界面要显示出来。
     */
    public int update(long id, String name, String jdbcUrl, String username,
                      String dialect, String description, int expectedRev, String by)
            throws SQLException {
        validateName(name);
        int next = expectedRev + 1;
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_datasource
                SET name = ?, jdbc_url = ?, username = ?, dialect = ?,
                    password_env = ?, description = ?, rev = ?, updated_by = ?
                WHERE id = ? AND rev = ? AND deleted_at IS NULL
                """)) {
            ps.setString(1, name);
            ps.setString(2, jdbcUrl);
            ps.setString(3, username);
            ps.setString(4, dialect);
            ps.setString(5, passwordEnvName(name));
            ps.setString(6, description);
            ps.setInt(7, next);
            ps.setString(8, by);
            ps.setLong(9, id);
            ps.setInt(10, expectedRev);
            int n = ps.executeUpdate();
            if (n == 0) {
                throw new ModelStore.ConflictException(id, expectedRev, currentRev(id));
            }
        }
        return next;
    }

    /** 软删除。历史查询审计里还引着这个名字，物理删会让回溯断掉。 */
    public void delete(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_datasource SET deleted_at = CURRENT_TIMESTAMP
                WHERE name = ? AND deleted_at IS NULL
                """)) {
            ps.setString(1, name);
            ps.executeUpdate();
        }
    }

    /** 已软删的同名记录 id。没有返回 null。 */
    private Long deletedIdOf(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id FROM cairn_datasource WHERE name = ? AND deleted_at IS NOT NULL")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        }
    }

    private int currentRev(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT rev FROM cairn_datasource WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : -1;
            }
        }
    }

    /**
     * 试连。**不经过连接池** —— 池会掩盖失败（它可能拿到一条
     * 早就断了但还没被淘汰的连接）。
     *
     * <p>超时设得很短：运维点「测试」时不该等 30 秒。
     * 连不上就是连不上，慢速失败在这里没有价值。
     */
    public TestResult test(Entry e) {
        long start = System.nanoTime();
        String pass = passwordFor(e);
        if (pass == null) {
            return new TestResult(false, 0, null,
                    "环境变量 " + e.passwordEnv() + " 没有设置 —— "
                            + "服务端启动前要导出它，否则这个数据源连不上。");
        }
        Properties props = new Properties();
        props.setProperty("user", e.username() == null ? "" : e.username());
        props.setProperty("password", pass);
        // 驱动层超时。不同驱动认的键不一样，所以两个都设。
        props.setProperty("connectTimeout", "5000");
        props.setProperty("loginTimeout", "5");
        try (Connection c = DriverManager.getConnection(e.jdbcUrl(), props)) {
            String product = c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion();
            long ms = (System.nanoTime() - start) / 1_000_000;
            return new TestResult(true, ms, product, "连接成功");
        } catch (SQLException ex) {
            long ms = (System.nanoTime() - start) / 1_000_000;
            // 消息原样返回 —— 运维要靠它判断是密码错、网络不通还是库不存在。
            // 这里不涉及凭据泄露：JDBC 的错误消息不含密码。
            return new TestResult(false, ms, null, ex.getMessage());
        }
    }

    /**
     * 把注册表里的数据源变成可执行的 {@link com.liusongbo.cairn.exec.DataSources}。
     *
     * <p>与 {@link com.liusongbo.cairn.web.RuntimeConfig#dataSources()} 的区别：
     * 那个只有一个通配数据源，来自环境变量；这个按名字注册，
     * 每个数据源可以有**自己的方言**（一个部署里同时连 MySQL 与 PG 是常见的）。
     *
     * <p>密码缺失的数据源**跳过并记日志**，而不是让整个服务起不来 ——
     * 一个数据源配错了不该让其他模型也查不了。但日志必须是 WARN，
     * 因为它会让引用它的模型在查询时报「数据源没有配置」，而那个错误
     * 看起来像是模型的问题。
     */
    public List<com.liusongbo.cairn.exec.DataSourceConfig> toConfigs() throws SQLException {
        List<com.liusongbo.cairn.exec.DataSourceConfig> out = new ArrayList<>();
        for (Entry e : list()) {
            String pass = passwordFor(e);
            if (pass == null) {
                log.warn("数据源「{}」没有密码（环境变量 {} 未设置），已跳过。"
                                + "引用它的模型会查询失败。",
                        e.name(), e.passwordEnv() == null
                                ? passwordEnvName(e.name()) : e.passwordEnv());
                continue;
            }
            com.liusongbo.cairn.spec.emit.SqlDialect dialect;
            try {
                dialect = com.liusongbo.cairn.spec.emit.SqlDialect.of(e.dialect());
            } catch (IllegalArgumentException ex) {
                log.warn("数据源「{}」的方言「{}」不认识，已跳过：{}",
                        e.name(), e.dialect(), ex.getMessage());
                continue;
            }
            out.add(new com.liusongbo.cairn.exec.DataSourceConfig(
                    e.name(), dialect, e.jdbcUrl(), e.username(), pass,
                    new com.liusongbo.cairn.exec.DataSourceConfig.PoolSettings(
                            (int) envLong("CAIRN_POOL_SIZE", 10),
                            (int) envLong("CAIRN_POOL_MIN_IDLE", 2),
                            envLong("CAIRN_POOL_CONNECTION_TIMEOUT_MS", 10_000),
                            envLong("CAIRN_POOL_IDLE_TIMEOUT_MS", 600_000),
                            envLong("CAIRN_POOL_MAX_LIFETIME_MS", 1_800_000))));
        }
        return out;
    }

    private static long envLong(String key, long fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 从环境变量取密码。取不到返回 null。 */
    static String passwordFor(Entry e) {
        String env = e.passwordEnv();
        if (env == null || env.isBlank()) {
            env = passwordEnvName(e.name());
        }
        String v = System.getenv(env);
        return v == null || v.isBlank() ? null : v;
    }

    /**
     * 数据源名 → 密码环境变量名。
     *
     * <p>约定：{@code CAIRN_DS_<NAME>_PASSWORD}，全大写，
     * 非字母数字换成下划线。名字里的短横在 shell 里要转义，
     * 换成下划线能避免「导出了却没生效」这种排查半小时的问题。
     */
    public static String passwordEnvName(String name) {
        String up = name == null ? "" : name.toUpperCase(java.util.Locale.ROOT)
                .replaceAll("[^A-Z0-9]", "_");
        return "CAIRN_DS_" + up + "_PASSWORD";
    }

    /**
     * 名字校验。
     *
     * <p>它要拼进环境变量名，所以字符集必须窄。放宽到允许点号、
     * 空格的话，{@code CAIRN_DS_A B_PASSWORD} 根本没法 export。
     */
    private static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("数据源名不能为空");
        }
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]*")) {
            throw new IllegalArgumentException(
                    "数据源名只能以字母开头，包含字母、数字、下划线、短横："
                            + name);
        }
    }

    private static Entry map(ResultSet rs) throws SQLException {
        return new Entry(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("jdbc_url"),
                rs.getString("username"),
                rs.getString("dialect"),
                rs.getString("password_env"),
                rs.getString("description"),
                rs.getInt("rev"),
                rs.getString("updated_by"));
    }
}
