package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlDialect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 连接池配置的测试。
 *
 * <p>池参数是部署方的决定（几个实例 × 数据库能承受多少连接），
 * 所以这些测试验的是**配置校验**：写错的值要在启动时失败，
 * 而不是等到并发上来才发现。
 */
@DisplayName("连接池配置")
class PoolSettingsTest {

    private static final DataSourceConfig.PoolSettings DEFAULTS =
            DataSourceConfig.PoolSettings.defaults();

    @Nested
    @DisplayName("校验")
    class Validation {

        @Test
        @DisplayName("池大小必须为正")
        void maxPoolSizeMustBePositive() {
            assertThatThrownBy(() -> new DataSourceConfig.PoolSettings(
                    0, 0, 1000, 600_000, 1_800_000))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("maxPoolSize");
        }

        @Test
        @DisplayName("minIdle 不能超过 maxPoolSize")
        void minIdleCannotExceedMax() {
            assertThatThrownBy(() -> new DataSourceConfig.PoolSettings(
                    4, 10, 1000, 600_000, 1_800_000))
                    .as("minIdle > max 的话池永远达不到 minIdle，会一直尝试建连接")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("minIdle");
        }

        @Test
        @DisplayName("idleTimeout 不能大于 maxLifetime")
        void idleCannotExceedLifetime() {
            assertThatThrownBy(() -> new DataSourceConfig.PoolSettings(
                    4, 1, 1000, 2_000_000, 1_000_000))
                    .as("写反了不会报错，只会让 idle 参数形同虚设 —— 所以在构造时就拦")
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("idleTimeoutMs");
        }

        @Test
        @DisplayName("连接超时必须为正，否则会立刻超时")
        void connectionTimeoutMustBePositive() {
            assertThatThrownBy(() -> new DataSourceConfig.PoolSettings(
                    4, 1, 0, 600_000, 1_800_000))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("connectionTimeoutMs");
        }
    }

    @Nested
    @DisplayName("默认值与便捷构造")
    class Defaults {

        @Test
        @DisplayName("默认值自洽 —— 能通过自己的校验")
        void defaultsAreValid() {
            assertThat(DEFAULTS.maxPoolSize()).isPositive();
            assertThat(DEFAULTS.minIdle()).isLessThanOrEqualTo(DEFAULTS.maxPoolSize());
            assertThat(DEFAULTS.idleTimeoutMs()).isLessThanOrEqualTo(DEFAULTS.maxLifetimeMs());
        }

        @Test
        @DisplayName("只调池大小的小构造器会把 minIdle 收进范围")
        void withMaxPoolSizeClampsMinIdle() {
            var small = DEFAULTS.withMaxPoolSize(1);

            assertThat(small.maxPoolSize()).isEqualTo(1);
            assertThat(small.minIdle())
                    .as("默认 minIdle 是 2，调到 1 时必须收到 1，否则构造会失败")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("DataSourceConfig 只给池大小时用默认的其余参数")
        void configWithOnlyPoolSize() {
            var c = new DataSourceConfig("dw", SqlDialect.MYSQL,
                    "jdbc:mysql://x/y", "u", "p", 3);

            assertThat(c.pool().maxPoolSize()).isEqualTo(3);
            assertThat(c.pool().connectionTimeoutMs())
                    .isEqualTo(DEFAULTS.connectionTimeoutMs());
        }

        @Test
        @DisplayName("config 不传池参数时用默认值")
        void configWithoutPoolUsesDefaults() {
            var c = new DataSourceConfig("dw", SqlDialect.MYSQL,
                    "jdbc:mysql://x/y", "u", "p", null);

            assertThat(c.pool()).isEqualTo(DEFAULTS);
        }
    }

    @Nested
    @DisplayName("数据源名推断")
    class DatasourceNaming {

        @Test
        @DisplayName("source 的第一段是数据源名")
        void firstSegment() {
            assertThat(DataSourceConfig.datasourceOf("dw.orders")).isEqualTo("dw");
            assertThat(DataSourceConfig.datasourceOf("dw.schema.orders")).isEqualTo("dw");
        }

        @Test
        @DisplayName("没有点号时用整段")
        void noDot() {
            assertThat(DataSourceConfig.datasourceOf("orders")).isEqualTo("orders");
        }

        @Test
        @DisplayName("空值给一个可读的默认名，不是 null")
        void blank() {
            assertThat(DataSourceConfig.datasourceOf(null)).isEqualTo("<default>");
            assertThat(DataSourceConfig.datasourceOf("  ")).isEqualTo("<default>");
        }
    }

    @Nested
    @DisplayName("注册表")
    class Registry {

        @Test
        @DisplayName("未配置的数据源抛出异常时带上已配置的名字")
        void unknownDatasourceListsConfigured() {
            var sources = new DataSources(List.of(
                    new DataSourceConfig("a", SqlDialect.MYSQL, "jdbc:mysql://x/y", "u", "p", 2),
                    new DataSourceConfig("b", SqlDialect.POSTGRESQL,
                            "jdbc:postgresql://x/y", "u", "p", 2)));

            assertThatThrownBy(() -> sources.connect("c"))
                    .isInstanceOf(DataSources.UnknownDatasourceException.class)
                    .hasMessageContaining("a")
                    .hasMessageContaining("b");
        }

        @Test
        @DisplayName("重名的数据源在构造时就失败")
        void duplicateNamesRejected() {
            var c = new DataSourceConfig("dw", SqlDialect.MYSQL, "jdbc:mysql://x/y", "u", "p", 2);

            assertThatThrownBy(() -> new DataSources(List.of(c, c)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("重名");
        }
    }
}
