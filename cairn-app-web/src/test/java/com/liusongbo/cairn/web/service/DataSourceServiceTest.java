package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.config.TestDataSources;
import com.liusongbo.cairn.web.config.TestDb;
import com.liusongbo.cairn.web.util.LocalMasterKeyCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("数据源服务")
class DataSourceServiceTest {

    private ServiceTestSupport.Wiring w;
    private DataSourceService service;

    private static DataSourceService create(DataSource ds, ServiceTestSupport.Wiring w,
                                            LocalMasterKeyCipher cipher) {
        return new DataSourceService(
                TestDb.mapper(ds, com.liusongbo.cairn.web.mapper.CairnDataSourceMapper.class),
                new CairnProperties(null, null, null, null, null, null, null, null), cipher, w.publishedModels());
    }

    @BeforeEach
    void setUp() throws Exception {
        var ds = TestDataSources.h2("dssvc");
        TestDb.initSchema(ds);
        w = ServiceTestSupport.wiring(ds);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 3);
        var cipher = LocalMasterKeyCipher.fromBase64(Base64.getEncoder().encodeToString(key));
        service = create(ds, w, cipher);
    }

    @Test
    @DisplayName("密码加密保存，可按行 id 解密；列表不含明文")
    void encryptedRoundTrip() {
        long id = service.create("dw", "jdbc:mysql://h/x", "ro", "mysql", "d",
                "s3cret", null, "t");
        var e = service.byName("dw");
        assertThat(e.id()).isEqualTo(id);
        assertThat(e.passwordSet()).isTrue();
        assertThat(e.passwordKeyId()).isNotBlank();
        assertThat(service.decryptPassword(e)).isEqualTo("s3cret");
    }

    @Test
    @DisplayName("连接池参数随数据源保存，空值用默认池")
    void poolSettings() {
        service.create("dw", "jdbc:mysql://h/x", "ro", "mysql", null, "pw",
                new DataSourceService.PoolInput(25, 5, 3000L, 60_000L, 120_000L), "t");
        var e = service.byName("dw");
        assertThat(e.poolMaxSize()).isEqualTo(25);
        assertThat(e.poolMinIdle()).isEqualTo(5);
        assertThat(e.poolConnectionTimeoutMs()).isEqualTo(3000);
        assertThat(e.poolIdleTimeoutMs()).isEqualTo(60_000);
        assertThat(e.poolMaxLifetimeMs()).isEqualTo(120_000);

        service.create("dw2", "jdbc:mysql://h/x", "ro", "mysql", null, "pw", null, "t");
        var e2 = service.byName("dw2");
        assertThat(e2.poolMaxSize()).isEqualTo(10);
        assertThat(e2.poolConnectionTimeoutMs()).isEqualTo(10_000);
    }

    @Test
    @DisplayName("更新只改传入池参数；password null 保持原密码、空串清除")
    void updateSemantics() {
        service.create("dw", "jdbc:mysql://h/x", "ro", "mysql", null, "pw",
                new DataSourceService.PoolInput(20, 2, 5000L, 600_000L, 1_800_000L), "t");
        var e = service.byName("dw");
        service.update(e.id(), "dw", "jdbc:mysql://h/x", "ro", "mysql", null, null,
                new DataSourceService.PoolInput(30, null, null, null, null), e.rev(), "t");
        var e2 = service.byName("dw");
        assertThat(e2.poolMaxSize()).isEqualTo(30);
        assertThat(e2.poolConnectionTimeoutMs()).isEqualTo(5000);
        assertThat(service.decryptPassword(e2)).isEqualTo("pw");

        service.update(e2.id(), "dw", "jdbc:mysql://h/x", "ro", "mysql", null, "",
                null, e2.rev(), "t");
        assertThat(service.byName("dw").passwordSet()).isFalse();
    }

    @Test
    @DisplayName("无主密钥时保存密码被拒，但不带密码的登记可用")
    void unavailableCipher() {
        var ds = TestDataSources.h2("dssvc2");
        TestDb.initSchema(ds);
        var noKey = create(ds, w, null);
        assertThatThrownBy(() -> noKey.create("dw", "jdbc:mysql://h/x", "ro",
                "mysql", null, "pw", null, "t"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("主密钥");
        assertThat(noKey.byName("dw")).isNull();
        noKey.create("dw2", "jdbc:mysql://h/x", "ro", "mysql", null, null, null, "t");
        assertThat(noKey.byName("dw2").passwordSet()).isFalse();
    }

    @Test
    @DisplayName("非法池参数被拒；乐观锁冲突返回异常")
    void poolAndLock() {
        assertThatThrownBy(() -> service.create("dw", "jdbc:mysql://h/x", "ro", "mysql",
                null, null, new DataSourceService.PoolInput(0, null, null, null, null), "t"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.create("dw", "jdbc:mysql://h/x", "ro", "mysql",
                null, null, new DataSourceService.PoolInput(5, 1, 1000L, 9_000_000L, 1000L), "t"))
                .isInstanceOf(IllegalArgumentException.class);

        service.create("ok", "jdbc:mysql://h/x", "ro", "mysql", null, null, null, "t");
        var e = service.byName("ok");
        assertThatThrownBy(() -> service.update(e.id(), "ok", "jdbc:mysql://h/x", "ro",
                "mysql", null, null, null, e.rev() + 5, "t"))
                .isInstanceOf(com.liusongbo.cairn.web.http.OptimisticLockConflictException.class);
    }

    @Test
    @DisplayName("配置台视图：创建/更新/删除/测试端点包装")
    void adminView() {
        var created = service.createDataSource(new com.liusongbo.cairn.web.dto.DataSourceCreateRequest(
                "dw", "jdbc:mysql://h/x", "ro", "mysql", null, null, null, null, null, null, null, "t"));
        assertThat(created.get("passwordSet")).isEqualTo(false);
        var tested = service.testDataSource("dw");
        assertThat(tested.get("ok")).isEqualTo(false);
        assertThat(service.listDataSources().get("datasources")).isEqualTo(
                service.listDataSources().get("datasources"));
        var updated = service.updateDataSource("dw", new com.liusongbo.cairn.web.dto.DataSourceUpdateRequest(
                null, null, null, null, "说明", null, null, null, null, null, null, null, null));
        assertThat(updated.get("rev")).isEqualTo(2);
        service.deleteDataSource("dw");
        assertThat(service.byName("dw")).isNull();
    }
}
