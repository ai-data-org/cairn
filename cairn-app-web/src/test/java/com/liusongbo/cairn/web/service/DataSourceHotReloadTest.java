package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.util.LocalMasterKeyCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 数据源热更新：配置台创建/改名/删除后，运行中的查询与发布校验立即改用新连接池。
 */
@DisplayName("数据源热更新")
class DataSourceHotReloadTest {

    private DataSource cairnDb;
    private DataSourceService service;
    private DataSourceRuntime runtime;

    @BeforeEach
    void setUp() {
        cairnDb = TestDataSources.h2("hotreload");
        TestDb.initSchema(cairnDb);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 7);
        var cipher = LocalMasterKeyCipher.fromBase64(Base64.getEncoder().encodeToString(key));
        service = new DataSourceService(
                TestDb.mapper(cairnDb, com.liusongbo.cairn.web.mapper.CairnDataSourceMapper.class),
                new CairnProperties(null, null, null, null, null, null, null, null), cipher, null);
        runtime = new DataSourceRuntime(service,
                new CairnProperties(null, null, null, null, null, null, null, null),
                "mysql",
                () -> new DataSources(java.util.List.of()));
        runtime.initialize();
    }

    @Test
    @DisplayName("启动时无数据源 → /query 视为空；登记后立即可查")
    void registerTakesEffectImmediately() throws Exception {
        assertThat(runtime.current().isEmpty()).isTrue();
        assertThat(runtime.runner().isEmpty()).isTrue();

        DataSource biz = h2WithTable("hot_biz1");
        service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", bizUrl(biz), "mysql", "cairn", null, "pw", null, null, null, null, null, null));

        assertThat(runtime.current().isEmpty()).isFalse();
        assertThat(runtime.runner().isEmpty()).isFalse();
        assertThat(runtime.current().names()).containsExactly("dw");
        assertThat(runtime.registryDriven()).isTrue();
        assertThat(runtime.status().get("activeDialect")).isEqualTo("mysql");
        try (Connection c = runtime.runner().sources().connect("dw")) {
            assertThat(c.isValid(2)).isTrue();
        }
    }

    @Test
    @DisplayName("修改 JDBC URL 后立即切换到新库")
    void updateSwitchesTarget() throws Exception {
        DataSource a = h2WithTable("hot_a");
        DataSource b = h2WithTable("hot_b");
        service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", bizUrl(a), "mysql", "cairn", null, "pw", null, null, null, null, null, null));
        var e = service.byName("dw");
        service.updateDataSource("dw", new com.liusongbo.cairn.web.dto.DataSourceUpdateRequest(
                null, bizUrl(b), "mysql", null, null, null, null, null, null, null, null, e.rev(), null));

        try (Connection c = runtime.current().connect("dw");
             Statement st = c.createStatement();
             var rs = st.executeQuery("SELECT COUNT(*) FROM probe")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(2);
        }
    }

    @Test
    @DisplayName("删除最后一个数据源后回到空（或环境变量回落）")
    void deleteFallsBack() throws Exception {
        DataSource a = h2WithTable("hot_del");
        service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", bizUrl(a), "mysql", "cairn", null, "pw", null, null, null, null, null, null));
        assertThat(runtime.current().isEmpty()).isFalse();

        service.deleteDataSource("dw");

        assertThat(runtime.current().isEmpty()).isTrue();
        assertThat(runtime.registryDriven()).isFalse();
    }

    @Test
    @DisplayName("注册表里有数据源时以注册表为准；注册表为空时回落到环境变量通配")
    void fallsBackToEnvWhenRegistryEmpty() throws Exception {
        DataSource env = h2WithTable("hot_env");
        DataSources envSources = new DataSources(java.util.List.of(new DataSourceConfig(
                "*", SqlDialect.MYSQL, bizUrl(env), "cairn", "pw", 2)));
        var rt = new DataSourceRuntime(service,
                new CairnProperties(null, null, null, null, null, null, null, null), "mysql",
                () -> envSources);
        rt.initialize();
        assertThat(rt.current().names()).containsExactly("*");
        assertThat(rt.registryDriven()).isFalse();

        DataSource a = h2WithTable("hot_reg");
        service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", bizUrl(a), "mysql", "cairn", null, "pw", null, null, null, null, null, null));
        assertThat(rt.current().names()).containsExactly("dw");
        assertThat(rt.registryDriven()).isTrue();

        service.deleteDataSource("dw");
        assertThat(rt.current().names()).containsExactly("*");
        assertThat(rt.registryDriven()).isFalse();
    }

    @Test
    @DisplayName("建池失败保留旧池并暴露 reloadError")
    void failedRebuildKeepsOldPool() throws Exception {
        DataSource a = h2WithTable("hot_keep");
        service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", bizUrl(a), "mysql", "cairn", null, "pw", null, null, null, null, null, null));
        var e = service.byName("dw");
        // H2 驱动收到一个畸形 URL：Hikari 配置阶段就会失败
        service.updateDataSource("dw", new com.liusongbo.cairn.web.dto.DataSourceUpdateRequest(
                null, "not-a-jdbc-url", "mysql", null, null, null, null, null, null, null, null, e.rev(), null));

        assertThat(runtime.current().names()).containsExactly("dw");
        assertThat(runtime.lastReloadError()).isNotNull();
        assertThat(service.listDataSources().get("reloadError")).isNotNull();
    }

    @Test
    @DisplayName("另一实例改了注册表：refreshIfChanged 检测到指纹变化后重建；未变化时不重建")
    void refreshIfChangedRebuildsOnlyOnChange() throws Exception {
        DataSource a = h2WithTable("hot_refresh");
        // 模拟另一实例直接写库（绕过本实例的 DataSourceService 通知监听）
        var mapper = TestDb.mapper(cairnDb,
                com.liusongbo.cairn.web.mapper.CairnDataSourceMapper.class);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 7);
        var cipher = LocalMasterKeyCipher.fromBase64(Base64.getEncoder().encodeToString(key));
        var row = new com.liusongbo.cairn.web.entity.CairnDataSource();
        row.setName("dw");
        row.setJdbcUrl(bizUrl(a));
        row.setUsername("cairn");
        row.setDialect("mysql");
        row.setDescription("");
        row.setPoolMaxSize(10);
        row.setPoolMinIdle(2);
        row.setPoolConnectionTimeoutMs(10_000L);
        row.setPoolIdleTimeoutMs(600_000L);
        row.setPoolMaxLifetimeMs(1_800_000L);
        row.setPasswordEnc(cipher.encrypt("pw", "datasource:1"));
        row.setPasswordAlg(cipher.algorithm());
        row.setPasswordKeyId(cipher.keyId());
        row.setPasswordUpdatedAt(java.time.Instant.now());
        row.setRev(1);
        row.setUpdatedBy("other-instance");
        row.setUpdatedAt(java.time.Instant.now());
        mapper.insert(row);

        // 本实例尚未感知这条推入的行
        assertThat(runtime.current().isEmpty()).isTrue();
        assertThat(runtime.refreshIfChanged()).isTrue();
        assertThat(runtime.current().names()).containsExactly("dw");
        // 没变化时再次刷新：不重建
        assertThat(runtime.refreshIfChanged()).isFalse();
        // 另一实例软删除 → 指变 → 回到空
        mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.liusongbo.cairn.web.entity.CairnDataSource>()
                .eq(com.liusongbo.cairn.web.entity.CairnDataSource::getName, "dw")
                .set(com.liusongbo.cairn.web.entity.CairnDataSource::getDeletedAt,
                        java.time.Instant.now()));
        assertThat(runtime.refreshIfChanged()).isTrue();
        assertThat(runtime.current().isEmpty()).isTrue();
    }

    private static DataSource h2WithTable(String name) throws Exception {
        var ds = TestDataSources.h2(name);
        try (Connection c = ds.getConnection("sa", ""); Statement st = c.createStatement()) {
            st.execute("CREATE USER IF NOT EXISTS cairn PASSWORD 'pw'");
            st.execute("ALTER USER cairn ADMIN TRUE");
            st.execute("GRANT ALL ON SCHEMA PUBLIC TO cairn");
            st.execute("CREATE TABLE probe (id INT PRIMARY KEY)");
            st.execute("INSERT INTO probe VALUES (1), (2)");
        }
        return ds;
    }

    private static String bizUrl(DataSource ds) throws Exception {
        String url = ds.unwrap(org.h2.jdbcx.JdbcDataSource.class).getURL();
        // DB_CLOSE_DELAY=-1 需要管理员权限；连接池用普通用户 cairn 时去掉它，
        // 只要 sa 连接还开着，内存库就还在。
        return url.replace(";DB_CLOSE_DELAY=-1", "");
    }
}
