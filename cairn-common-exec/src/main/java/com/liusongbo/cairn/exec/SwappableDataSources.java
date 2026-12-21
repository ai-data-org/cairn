package com.liusongbo.cairn.exec;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;

/**
 * 可在运行时原子替换的数据源注册表。
 *
 * <h2>为什么要有它</h2>
 *
 * <p>{@link QueryRunner} 持有数据源表。配置台里登记、修改、删除数据源后，
 * 新的查询应当立刻用新的连接，而不是等重启。让 {@code QueryRunner} 直接持有
 * {@code SwappableDataSources}，调用方只需 {@link #swap} 换掉内部委托即可 ——
 * 不需要重建 {@code QueryRunner}，也不需要给每个调用点传新引用。
 *
 * <p>{@link #swap} 只负责切换引用，**不关闭**旧实例：旧连接池的生命周期
 * 归调用方（例如 {@code DataSourceRuntime}）管理 —— 切换后关闭旧池，
 * 但要在新池已经可用之后。
 *
 * <h2>切换瞬间的查询</h2>
 *
 * <p>一个查询可能刚好在切换前拿到旧引用、在旧池关闭后取连接。此时
 * 若委托已经换成了新实例，{@link #connect} 会重试一次；只有新旧都没有
 * 该数据源（或新池也连不上）才把错误抛出去。
 */
public final class SwappableDataSources extends DataSources {

    private volatile DataSources current;

    public SwappableDataSources(DataSources initial) {
        super(List.of());
        this.current = initial == null ? new DataSources(List.of()) : initial;
    }

    /** 当前生效的数据源表。 */
    public DataSources current() {
        return current;
    }

    /**
     * 替换当前数据源表，返回被替换的旧实例（由调用方决定何时关闭）。
     */
    public DataSources swap(DataSources next) {
        DataSources n = next == null ? new DataSources(List.of()) : next;
        DataSources prev = this.current;
        this.current = n;
        return prev;
    }

    @Override
    public Connection connect(String name) throws SQLException {
        DataSources first = current;
        try {
            return first.connect(name);
        } catch (SQLException | UnknownDatasourceException e) {
            DataSources now = current;
            if (now != first) {
                return now.connect(name);
            }
            throw e;
        }
    }

    @Override
    public DataSourceConfig config(String name) {
        return current.config(name);
    }

    @Override
    public Set<String> names() {
        return current.names();
    }

    @Override
    public boolean isEmpty() {
        return current.isEmpty();
    }
}
