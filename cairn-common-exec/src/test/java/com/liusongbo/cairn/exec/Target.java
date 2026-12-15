package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlDialect;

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
public record Target(String label, SqlDialect dialect, Connector connector,
                     SchemaLoader schema, SchemaLoader schemaForComplex,
                     SchemaLoader schemaForComposite, SchemaLoader schemaForSelfJoin,
                     boolean available) {

    /** 开连接。返回的连接由测试负责关闭。 */
    @FunctionalInterface
    public interface Connector {
        Connection open() throws SQLException;
    }

    /**
     * 装填建表与数据。
     *
     * <p>抽成函数而不是写死调用 Fixture：Doris 的 DDL 与 MySQL/PG 不同
     * （数据模型、分桶、异步可见），见 {@link Fixture#createSchemaForDoris}。
     */
    @FunctionalInterface
    public interface SchemaLoader {
        void load(Connection conn) throws SQLException;
    }

    // ── 内置目标 ──

    /**
     * 建连接超时（秒）。
     *
     * <p><b>必须有。JDBC 默认的 TCP 连接超时是无限的。</b> 实测踩过：
     * Docker daemon 停掉之后容器处于半死状态 —— 端口还在监听，
     * 但握手包没人应答。{@code DriverManager.getConnection} 就这样挂了
     * <b>2 小时 22 分钟</b>才报错，整个测试套件被一个不存在的库卡住。
     *
     * <p>5 秒足够本机/局域网的库握手；连不上就该跳过，不该等。
     */
    static final int CONNECT_TIMEOUT_SECONDS = 5;

    /** 握手后的读超时（秒）。连上了但不说话，靠它兜底。 */
    static final int READ_TIMEOUT_SECONDS = 30;

    /**
     * 开一条测试连接。**所有测试连接都走这里**，别直接调
     * {@code DriverManager.getConnection} —— 那条路没有超时。
     */
    static Connection connect(String url, String user, String pass) throws SQLException {
        return connectWithTimeouts(url, user, pass, CONNECT_TIMEOUT_SECONDS, READ_TIMEOUT_SECONDS);
    }

    /**
     * 同上，但超时可指定。抽出来是为了让测试能用**秒级**超时去验行为 ——
     * 否则每跑一次测试就得等默认的几十秒。
     *
     * <p>生产路径 {@link #connect} 与测试路径共用这段，所以这里验到的
     * 参数拼接与驱动行为就是实际生效的那一份。
     */
    static Connection connectWithTimeouts(String url, String user, String pass,
                                          int connectSeconds, int readSeconds)
            throws SQLException {
        return java.sql.DriverManager.getConnection(
                withTimeoutParams(url, connectSeconds, readSeconds), user, pass);
    }

    /**
     * 给 URL 加上超时参数。抽成独立方法是为了**能被直接断言** ——
     * 超时行为依赖驱动内部实现，光靠「连接很快失败」验不准
     * （连一个关着的端口也会很快失败，那和超时无关）。
     *
     * <p>MySQL 系的 {@code connectTimeout} 是毫秒且同时约束握手读；
     * PostgreSQL 的 {@code connectTimeout} 只约束 TCP 建连（秒），
     * 握手读靠 {@code socketTimeout} —— 两个参数缺一不可。
     */
    static String withTimeoutParams(String url, int connectTimeoutSeconds) {
        return withTimeoutParams(url, connectTimeoutSeconds, READ_TIMEOUT_SECONDS);
    }

    static String withTimeoutParams(String url, int connectTimeoutSeconds, int readTimeoutSeconds) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("jdbc:postgresql:")) {
            String u = withParam(url, "connectTimeout", String.valueOf(connectTimeoutSeconds));
            return withParam(u, "socketTimeout", String.valueOf(readTimeoutSeconds));
        }
        // mysql / doris 走 MySQL 协议
        String u = withParam(url, "connectTimeout",
                String.valueOf(connectTimeoutSeconds * 1000));
        return withParam(u, "socketTimeout", String.valueOf(readTimeoutSeconds * 1000));
    }

    /** 给 JDBC URL 追加查询参数，正确区分「已有 ?」与「已有 &」。 */
    private static String withParam(String url, String key, String value) {
        String sep = url.contains("?") ? "&" : "?";
        return url + sep + key + "=" + value;
    }

    public static Target mysql() {
        String url = System.getProperty("cairn.test.mysql.jdbc",
                "jdbc:mysql://127.0.0.1:3306/chatdata_eval?allowPublicKeyRetrieval=true&useSSL=false");
        String user = System.getProperty("cairn.test.mysql.user", "root");
        String pass = System.getProperty("cairn.test.mysql.password", "root");
        return new Target("MySQL", SqlDialect.MYSQL,
                () -> connect(url, user, pass),
                Fixture::createSchema,
                ComplexFixture::createSchema,
                CompositeKeyFixture::createSchema,
                SelfJoinFixture::createSchema,
                probe("MySQL", url, user, pass));
    }

    public static Target postgresql() {
        String url = System.getProperty("cairn.test.pg.jdbc",
                "jdbc:postgresql://127.0.0.1:5433/postgres");
        String user = System.getProperty("cairn.test.pg.user", "postgres");
        String pass = System.getProperty("cairn.test.pg.password", "postgres");
        return new Target("PostgreSQL", SqlDialect.POSTGRESQL,
                () -> connect(url, user, pass),
                Fixture::createSchema,
                ComplexFixture::createSchema,
                CompositeKeyFixture::createSchema,
                SelfJoinFixture::createSchema,
                probe("PostgreSQL", url, user, pass));
    }

    /**
     * Apache Doris。MySQL 协议，默认 9030。
     *
     * <h2>为什么它的可用性判断要多一步</h2>
     *
     * <p>Doris 的 FE 起来不等于能查：BE 没注册或没 Alive 时，
     * 连库能成功、建表也能成功，但 {@code SELECT} 会报
     * "Backend not alive" 或直接超时。
     *
     * <p>如果只探「能连上」，差分测试会在一个查不了的集群上跑，
     * 报出一堆与语义无关的错 —— 那会掩盖真正的问题。
     * 所以探针要真的执行一次查询。
     */
    public static Target doris() {
        // 库名必须带上:Doris 的 JDBC 不像 MySQL 那样默认落到某个库,
        // 不写会得到 "No database selected"。
        String url = System.getProperty("cairn.test.doris.jdbc",
                "jdbc:mysql://127.0.0.1:9030/cairn_test");
        String user = System.getProperty("cairn.test.doris.user", "root");
        String pass = System.getProperty("cairn.test.doris.password", "");
        return new Target("Doris", SqlDialect.DORIS,
                () -> connect(url, user, pass),
                Fixture::createSchemaForDoris,
                ComplexFixture::createSchemaForDoris,
                CompositeKeyFixture::createSchemaForDoris,
                SelfJoinFixture::createSchemaForDoris,
                probeQuery("Doris", url, user, pass));
    }

    /**
     * 探测可用性。连不上就打印原因并返回 false —— 由测试用 {@code assumeTrue} 跳过。
     *
     * <p>不抛异常:一个库没起，不该让另一个库的测试也跑不了。
     */
    private static boolean probe(String label, String url, String user, String pass) {
        try (Connection c = connect(url, user, pass)) {
            return c.isValid(CONNECT_TIMEOUT_SECONDS);
        } catch (SQLException e) {
            System.err.println("[差分测试跳过 · " + label + "] 连不上 " + url + ":" + e.getMessage());
            return false;
        }
    }

    /**
     * 比 {@link #probe} 更严的探针：真的跑一条查询。
     *
     * <p>用于 Doris —— 它的「能连上」与「能查」是两回事（见 {@link #doris()}）。
     */
    private static boolean probeQuery(String label, String url, String user, String pass) {
        try (Connection c = connect(url, user, pass);
             var st = c.createStatement()) {
            st.setQueryTimeout(5);
            theQuery(st);
            return true;
        } catch (SQLException e) {
            System.err.println("[差分测试跳过 · " + label + "] 能连上但查不了 "
                    + url + ":" + e.getMessage());
            return false;
        }
    }

    /** 探针查询。能用常量表达式就够 —— 不需要任何表，也不需要 BE 参与。 */
    private static void theQuery(java.sql.Statement st) throws SQLException {
        try (var rs = st.executeQuery("SELECT 1")) {
            rs.next();
        }
    }

    /** 全部内置目标。加新库只改这里。 */
    public static Target[] all() {
        return new Target[]{mysql(), postgresql(), doris()};
    }
}
