package com.liusongbo.cairn.web.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** application.yml / 环境变量到 {@link CairnProperties} 的绑定。 */
@DisplayName("运行时配置绑定")
class CairnPropertiesTest {

    private static CairnProperties bind(Map<String, Object> props) {
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("test", props));
        return CairnConfig.load(env);
    }

    @Test
    @DisplayName("classpath:/application.yml 提供默认值")
    void yamlDefaults() {
        var p = CairnConfig.load(CairnConfig.environment());
        assertThat(p.pool().size()).isEqualTo(10);
        assertThat(p.pool().minIdle()).isEqualTo(2);
        assertThat(p.pool().connectionTimeoutMs()).isEqualTo(10_000);
        assertThat(p.jdbc().configured()).isFalse();
        assertThat(p.secret().masterKey()).isEmpty();
        assertThat(p.cluster().syncIntervalMs()).isEqualTo(2000);
        assertThat(p.cluster().syncOnRequest()).isTrue();
    }

    @Test
    @DisplayName("yml 属性可绑定到 JDBC / 池 / 审计脱敏字段 / 本体 / 主密钥")
    void bindsYamlKeys() {
        var p = bind(Map.of(
                "cairn.jdbc.url", "jdbc:mysql://h:3306/db",
                "cairn.jdbc.user", "root",
                "cairn.jdbc.dialect", "mysql",
                "cairn.pool.size", 7,
                "cairn.audit.sensitive-fields", "phone,id_card",
                "cairn.ontology.file", "/tmp/ontology.yaml",
                "cairn.secret.master-key", "abc",
                "cairn.secret.master-key-file", "/tmp/key"));
        assertThat(p.jdbc().url()).isEqualTo("jdbc:mysql://h:3306/db");
        assertThat(p.jdbc().user()).isEqualTo("root");
        assertThat(p.jdbc().dialect()).isEqualTo("mysql");
        assertThat(p.pool().size()).isEqualTo(7);
        assertThat(p.audit().sensitiveFieldSet()).containsExactly("phone", "id_card");
        assertThat(p.ontology().file()).isEqualTo("/tmp/ontology.yaml");
        assertThat(p.secret().masterKey()).isEqualTo("abc");
        assertThat(p.secret().masterKeyFile()).isEqualTo("/tmp/key");
        assertThat(p.jdbcDialect().name()).isEqualTo("mysql");
    }

    @Test
    @DisplayName("多实例同步配置可绑定：间隔与按请求同步开关")
    void bindsClusterKeys() {
        var p = bind(Map.of(
                "cairn.cluster.sync-interval-ms", 5000,
                "cairn.cluster.sync-on-request", false));
        assertThat(p.cluster().syncIntervalMs()).isEqualTo(5000);
        assertThat(p.cluster().syncOnRequest()).isFalse();
    }

    @Test
    @DisplayName("业务库配置生成单通配数据源；没配时是空集合")
    void dataSourcesFromConfig() {
        assertThat(bind(Map.of()).dataSources().isEmpty()).isTrue();
        var ds = bind(Map.of(
                "cairn.jdbc.url", "jdbc:mysql://h:3306/db",
                "cairn.jdbc.user", "root",
                "cairn.jdbc.password", "secret")).dataSources();
        assertThat(ds.isEmpty()).isFalse();
        assertThat(ds.names()).containsExactly("*");
        assertThat(ds.config("*").dialect().name()).isEqualTo("mysql");
    }
}
