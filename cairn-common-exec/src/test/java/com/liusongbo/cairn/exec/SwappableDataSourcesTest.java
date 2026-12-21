package com.liusongbo.cairn.exec;

import com.liusongbo.cairn.spec.emit.SqlDialect;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 可热替换数据源表：切换后立即可见；切换瞬间的旧连接失败会回退到新表再试一次。 */
@DisplayName("SwappableDataSources")
class SwappableDataSourcesTest {

    private static DataSourceConfig cfg(String name) {
        return new DataSourceConfig(name, SqlDialect.MYSQL, "jdbc:mysql://h/" + name, "u", "p", 2);
    }

    @Test
    @DisplayName("swap 后 names/config/isEmpty 立即跟随新表，并返回旧实例")
    void swapSwitchesViews() {
        var a = new DataSources(List.of(cfg("a")));
        var b = new DataSources(List.of(cfg("b")));
        var s = new SwappableDataSources(a);

        assertThat(s.names()).containsExactly("a");
        assertThat(s.config("a")).isNotNull();
        assertThat(s.isEmpty()).isFalse();

        DataSources prev = s.swap(b);
        assertThat(prev).isSameAs(a);
        assertThat(s.names()).containsExactly("b");
        assertThat(s.config("a")).isNull();
        assertThat(s.isEmpty()).isFalse();

        s.swap(new DataSources(List.of()));
        assertThat(s.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("旧路径取连接失败时，若期间已切换则用新表重试一次")
    void retriesOnNewTableAfterSwap() throws Exception {
        var seen = new ArrayList<String>();
        var newTable = new DataSources(List.of(cfg("dw"))) {
            @Override
            protected Connection connect(DataSourceConfig config) {
                seen.add(config.name());
                return null;
            }
        };
        var s = new SwappableDataSources(new DataSources(List.of()));
        // 模拟切换发生在旧表 connect 抛错的时刻
        DataSources old = new DataSources(List.of(cfg("dw"))) {
            @Override
            protected Connection connect(DataSourceConfig config) throws SQLException {
                s.swap(newTable);
                throw new SQLException("旧池已关闭");
            }
        };
        s.swap(old);
        assertThat(s.connect("dw")).isNull();
        assertThat(seen).containsExactly("dw");
    }

    @Test
    @DisplayName("切换后仍不存在的数据源照样抛 UnknownDatasourceException")
    void unknownStillThrows() {
        var s = new SwappableDataSources(new DataSources(List.of(cfg("a"))));
        s.swap(new DataSources(List.of(cfg("b"))));
        assertThatThrownBy(() -> s.connect("a"))
                .isInstanceOf(DataSources.UnknownDatasourceException.class);
    }
}
