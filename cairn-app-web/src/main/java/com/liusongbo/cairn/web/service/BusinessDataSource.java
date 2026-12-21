package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.spec.model.Dataset;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.util.ClosureTableCheck;
import com.liusongbo.cairn.web.util.TableExistenceCheck;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;
import java.util.function.Function;
import com.liusongbo.cairn.web.http.Result;

/** 发布前校验（表是否存在、闭包表是否完整）所用的业务库连接。 */
@Component
public class BusinessDataSource {

    private static final Logger log = LoggerFactory.getLogger(BusinessDataSource.class);

    private final String defaultDialect;
    private final CairnProperties.Jdbc jdbc;
    private final Callable<Connection> defaultTableCheckConn;
    private volatile Callable<Connection> tableCheckConn;
    private volatile Function<String, Connection> businessConn;
    private volatile Function<String, String> businessDialect;

    public BusinessDataSource(@Value("${cairn.admin-dialect:postgresql}") String defaultDialect,
                              CairnProperties props) {
        this.defaultDialect = defaultDialect == null ? "postgresql" : defaultDialect;
        this.jdbc = props == null ? CairnProperties.Jdbc.empty() : props.jdbc();
        this.defaultTableCheckConn = () -> TableExistenceCheck.open(this.jdbc);
        this.tableCheckConn = defaultTableCheckConn;
    }

    public void setTableCheckConnection(Callable<Connection> supplier) {
        this.tableCheckConn = supplier == null ? defaultTableCheckConn : supplier;
    }

    public void setBusinessConnections(Function<String, Connection> open,
                                       Function<String, String> dialect) {
        this.businessConn = open;
        this.businessDialect = dialect;
    }

    /** 校验 source 指向的表存在。按数据源分批。 */
    public TableExistenceCheck.Result checkTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> TableExistenceCheck.checkDatasets(
                            datasets, c.conn(), c.dialect()),
                    TableExistenceCheck.Result::skip);
        }
        Connection conn = null;
        try {
            conn = tableCheckConn.call();
            return TableExistenceCheck.check(model, conn, SqlDialect.of(defaultDialect));
        } catch (Exception e) {
            log.warn("发布前表校验跳过：{}", e.getMessage());
            return TableExistenceCheck.Result.skip(
                    "连接业务库失败，未校验表是否存在：" + e.getMessage());
        } finally {
            closeQuietly(conn);
        }
    }

    /** 校验闭包表展开完整。按数据源分别验。 */
    public ClosureTableCheck.Result checkClosureTables(SemanticModel model) {
        if (businessConn != null) {
            return checkPerDatasource(model,
                    (datasets, c) -> ClosureTableCheck.checkDatasets(model, datasets, c.conn()),
                    ClosureTableCheck.Result::skip);
        }
        Connection conn = null;
        try {
            conn = tableCheckConn.call();
            return ClosureTableCheck.check(model, conn);
        } catch (Exception e) {
            log.warn("发布前闭包表校验跳过：{}", e.getMessage());
            return ClosureTableCheck.Result.skip(
                    "连接业务库失败，未校验闭包表：" + e.getMessage());
        } finally {
            closeQuietly(conn);
        }
    }

    private <R> R checkPerDatasource(
            SemanticModel model,
            BiFunction<java.util.Collection<Dataset>, DatasourceConn, R> checkOne,
            Function<String, R> skip) {
        List<String> skippedSources = new ArrayList<>();
        List<R> results = new ArrayList<>();
        for (var e : groupByDatasource(model).entrySet()) {
            Connection conn = null;
            try {
                conn = businessConn.apply(e.getKey());
            } catch (RuntimeException ex) {
                log.warn("发布校验跳过数据源「{}」：{}", e.getKey(), ex.getMessage());
                skippedSources.add(e.getKey() + "（" + ex.getMessage() + "）");
                continue;
            }
            try {
                results.add(checkOne.apply(e.getValue(),
                        new DatasourceConn(conn, dialectOfDatasource(e.getKey()))));
            } catch (RuntimeException ex) {
                log.warn("发布校验数据源「{}」出错：{}", e.getKey(), ex.getMessage());
                return skip.apply("校验数据源「" + e.getKey() + "」时出错：" + ex.getMessage());
            } finally {
                closeQuietly(conn);
            }
        }
        return merge(results, skippedSources, skip);
    }

    @SuppressWarnings("unchecked")
    private <R> R merge(List<R> results, List<String> skippedSources,
                        Function<String, R> skip) {
        for (R r : results) {
            if (r instanceof TableExistenceCheck.Result t) {
                if (!t.ok()) {
                    return r;
                }
                if (t.skipped()) {
                    skippedSources.add(t.reason());
                }
            } else if (r instanceof ClosureTableCheck.Result c) {
                if (!c.ok()) {
                    return r;
                }
                if (c.skipped()) {
                    skippedSources.add(c.reason());
                }
            }
        }
        if (results.isEmpty()) {
            return skip.apply("没有可校验的数据源连接");
        }
        if (!skippedSources.isEmpty()) {
            return skip.apply("这些数据源没法校验：" + String.join("、", skippedSources));
        }
        return results.get(0);
    }

    private SqlDialect dialectOfDatasource(String name) {
        if (businessDialect == null) {
            return SqlDialect.of(defaultDialect);
        }
        String d = businessDialect.apply(name);
        return d == null ? SqlDialect.of(defaultDialect) : SqlDialect.of(d);
    }

    private record DatasourceConn(Connection conn, SqlDialect dialect) {
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // 关闭失败不影响结论
            }
        }
    }

    private static Map<String, List<Dataset>> groupByDatasource(SemanticModel model) {
        Map<String, List<Dataset>> out = new LinkedHashMap<>();
        for (var ds : model.datasets().values()) {
            out.computeIfAbsent(DataSourceConfig.datasourceOf(ds.source()),
                    k -> new ArrayList<>()).add(ds);
        }
        return out;
    }
}
