package com.cairn.runtime.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * 从审计表取回放样本。见 ADR-0011。
 *
 * <h2>为什么取「能查」的与「被拒」的都要</h2>
 *
 * <p>只用成功的样本，看不到「这次发布会不会修复一些查询」。
 * 而修复是发布的价值证明之一 —— 只展示回归会让人以为每次发布都是坏事。
 *
 * <p>只用失败的样本，会漏掉「原本正常、发布后坏掉」这个最主要的风险。
 *
 * <h2>为什么按天限制而不是按条数</h2>
 *
 * <p>条数限制会让「最近一天有 100 万次查询」的场景只回放最早的 200 条。
 * 按天限制更符合直觉：影响面回答的是「最近这一段时间的查询会怎样」。
 *
 * <p>两者都限制：先按时间窗，再按条数（避免时间窗内太多）。
 */
public final class AuditSamples {

    private final Connection auditConn;

    public AuditSamples(Connection auditConn) {
        this.auditConn = auditConn;
    }

    /**
     * 取最近的查询样本。
     *
     * @param days  最近几天
     * @param limit 最多多少条。**按形状去重后再截断** ——
     *              同一个查询跑了 1000 次，回放 1000 次没有额外信息
     * @return 样本。审计表不存在或为空时返回空列表，**不抛异常**
     */
    public List<ImpactAnalysis.Sample> recent(int days, int limit) throws SQLException {
        // 按「指标 + 维度 + outcome」去重，再取每组的一条。
        // 这样既有成功样本也有失败样本，且不会被高频查询淹没。
        // 时间窗用「参数化推算」而不是方言函数：
        // DATEADD 是 H2/SQL Server 语法，DATE_SUB 是 MySQL，PG 用 interval。
        // 与其在三种方言之间分支，不如在 Java 里算好时间点再传进去。
        var since = java.sql.Timestamp.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(Math.abs(days))));
        String sql = """
                SELECT DISTINCT metrics, group_by, outcome
                FROM cairn_audit
                WHERE at_time >= ?
                  AND metrics IS NOT NULL
                LIMIT ?
                """;
        List<ImpactAnalysis.Sample> out = new ArrayList<>();
        try (PreparedStatement ps = auditConn.prepareStatement(sql)) {
            ps.setTimestamp(1, since);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ImpactAnalysis.Sample(
                            split(rs.getString("metrics")),
                            split(rs.getString("group_by")),
                            rs.getString("outcome")));
                }
            }
        } catch (SQLException e) {
            // 审计表不存在（没配审计）或结构不对 —— 返回空，由调用方
            // 明确告知「无法分析」，而不是假装「无影响」。
            if (isMissingTable(e)) {
                return List.of();
            }
            throw e;
        }
        return out;
    }

    /** 审计表里有多少条可回放的样本。前端用它决定要不要显示影响面。 */
    public int availableCount(int days) throws SQLException {
        // 同样在 Java 里算时间点，不依赖方言的日期函数
        var since = java.sql.Timestamp.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(Math.abs(days))));
        // CONCAT 而不是 ||：MySQL 里 || 默认是逻辑或。CONCAT 在
        // MySQL / PG / H2 上都能用。
        try (PreparedStatement ps = auditConn.prepareStatement("""
                SELECT COUNT(DISTINCT CONCAT(metrics, '|', COALESCE(group_by, '')))
                FROM cairn_audit
                WHERE at_time >= ?
                  AND metrics IS NOT NULL
                """)) {
            ps.setTimestamp(1, since);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return 0;
            }
            throw e;
        }
    }

    private static boolean isMissingTable(SQLException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String m = msg.toLowerCase(java.util.Locale.ROOT);
        return m.contains("doesn't exist") || m.contains("does not exist")
                || m.contains("not found") || m.contains("unknown table");
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(csv.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
