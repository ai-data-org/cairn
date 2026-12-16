package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.secret.LocalMasterKeyCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("数据源注册表：加密密码与独立连接池")
class DataSourceStoreTest {

    private CairnDataSourceRepository store;

    @BeforeEach
    void setUp() throws Exception {
        var ds = TestDataSources.h2("dsstore");
        TestRepositories.initSchema(ds);
        byte[] key = new byte[32];
        java.util.Arrays.fill(key, (byte) 3);
        var cipher = LocalMasterKeyCipher.fromBase64(Base64.getEncoder().encodeToString(key));
        store = TestRepositories.dataSources(ds, cipher);
    }

    @Test
    @DisplayName("密码加密保存，可按行 id 解密；列表不含明文")
    void encryptedPasswordRoundTrip() throws Exception {
        long id = store.create("dw", "jdbc:mysql://h/x", "ro", "mysql", "d",
                "s3cret", null, "t");
        var e = store.byName("dw");

        assertThat(e.id()).isEqualTo(id);
        assertThat(e.passwordSet()).isTrue();
        assertThat(e.passwordKeyId()).isNotBlank();
        assertThat(store.decryptPassword(e)).isEqualTo("s3cret");
    }

    @Test
    @DisplayName("连接池参数随数据源保存，空值用默认池")
    void poolSettings() throws Exception {
        store.create("dw", "jdbc:mysql://h/x", "ro", "mysql", null, "pw",
                new CairnDataSourceRepository.PoolInput(25, 5, 3000L, 60_000L, 120_000L), "t");
        var e = store.byName("dw");

        assertThat(e.poolMaxSize()).isEqualTo(25);
        assertThat(e.poolMinIdle()).isEqualTo(5);
        assertThat(e.poolConnectionTimeoutMs()).isEqualTo(3000);
        assertThat(e.poolIdleTimeoutMs()).isEqualTo(60_000);
        assertThat(e.poolMaxLifetimeMs()).isEqualTo(120_000);

        store.create("dw2", "jdbc:mysql://h/x", "ro", "mysql", null, "pw", null, "t");
        var e2 = store.byName("dw2");
        assertThat(e2.poolMaxSize()).isEqualTo(10);
        assertThat(e2.poolConnectionTimeoutMs()).isEqualTo(10_000);
    }

    @Test
    @DisplayName("更新时只改传入的池参数；password null 保持原密码、空串清除")
    void updateSemantics() throws Exception {
        store.create("dw", "jdbc:mysql://h/x", "ro", "mysql", null, "pw",
                new CairnDataSourceRepository.PoolInput(20, 2, 5000L, 600_000L, 1_800_000L), "t");
        var e = store.byName("dw");

        store.update(e.id(), "dw", "jdbc:mysql://h/x", "ro", "mysql", null, null,
                new CairnDataSourceRepository.PoolInput(30, null, null, null, null), e.rev(), "t");
        var e2 = store.byName("dw");
        assertThat(e2.poolMaxSize()).isEqualTo(30);
        assertThat(e2.poolConnectionTimeoutMs()).isEqualTo(5000);
        assertThat(store.decryptPassword(e2)).isEqualTo("pw");

        store.update(e2.id(), "dw", "jdbc:mysql://h/x", "ro", "mysql", null, "",
                null, e2.rev(), "t");
        assertThat(store.byName("dw").passwordSet()).isFalse();
    }

    @Test
    @DisplayName("无主密钥时保存密码被拒，但不带密码的登记可用")
    void unavailableCipher() throws Exception {
        var ds = TestDataSources.h2("dsstore2");
        TestRepositories.initSchema(ds);
        var noKey = TestRepositories.dataSources(ds, null);
        assertThatThrownBy(() -> noKey.create("dw", "jdbc:mysql://h/x", "ro",
                "mysql", null, "pw", null, "t"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("主密钥");
        assertThat(noKey.byName("dw")).isNull();
        // 不带密码可以登记
        noKey.create("dw2", "jdbc:mysql://h/x", "ro", "mysql", null, null, null, "t");
        assertThat(noKey.byName("dw2").passwordSet()).isFalse();
    }

    @Test
    @DisplayName("非法池参数（maxSize <= 0 / idle > lifetime）被拒")
    void invalidPool() {
        assertThatThrownBy(() -> store.create("dw", "jdbc:mysql://h/x", "ro", "mysql",
                null, null, new CairnDataSourceRepository.PoolInput(0, null, null, null, null), "t"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.create("dw", "jdbc:mysql://h/x", "ro", "mysql",
                null, null, new CairnDataSourceRepository.PoolInput(5, 1, 1000L, 9_000_000L, 1_000L), "t"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
