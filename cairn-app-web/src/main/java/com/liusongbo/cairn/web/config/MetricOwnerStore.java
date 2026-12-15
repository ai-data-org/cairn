package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 指标的治理元数据：责任人、SLA、复核周期。
 *
 * <h2>为什么挂在「模型名 + 指标名」上，而不是模型版本上</h2>
 *
 * <p>「谁负责这个数」是组织事实，不是语义事实。它不随模型改版而变 ——
 * 换个责任人要发布一个新模型版本，那显然不对。反过来，指标改名或删掉时
 * 这条记录就成了孤儿，而孤儿**必须能被看见**：一条挂在已不存在指标上的
 * 责任人，会让人以为那个数还有人在盯着。
 *
 * <p>所以 {@link Review} 在读取时会拿当前已发布模型对账，把孤儿单独列出来。
 * 这里不做外键 —— 模型可以软删、指标可以随版本改名，硬约束会在正常
 * 编辑流程里制造无谓的失败。
 *
 * <h2>为什么不写进 Ossie 文档</h2>
 *
 * <p>写进去就要跟着版本走。见上面的第一条理由。
 */
public final class MetricOwnerStore {

    private final Connection conn;

    public MetricOwnerStore(Connection conn) {
        this.conn = conn;
    }

    /**
     * 一条责任人记录。
     *
     * @param modelName  模型名
     * @param metricName 指标名
     * @param owner      主责人
     * @param backup     备用责任人。主责不在时找谁 —— 单点责任制在休假时等于没有
     * @param sla        SLA 自由文本。**不解析** —— 解析它会催生一套调度语义，
     *                   而那件事这个产品不做（见产品规划「明确不做的」）
     * @param reviewDays 复核周期（天）。null 表示不复核
     * @param rev        乐观锁版本号
     */
    public record Entry(
            String modelName,
            String metricName,
            String owner,
            String backup,
            String sla,
            Integer reviewDays,
            String description,
            int rev,
            String updatedBy,
            Instant updatedAt
    ) {
        /**
         * 复核到期了没有。
         *
         * @param now 当前时间。传参而不是内部取 —— 测试要能控制它，
         *            而「今天到期」这种判断在测试里用真实时间会飘
         */
        public boolean reviewOverdue(Instant now) {
            if (reviewDays == null || reviewDays <= 0 || updatedAt == null) {
                return false;
            }
            return updatedAt.plusSeconds(reviewDays * 86400L).isBefore(now);
        }
    }

    /**
     * 对账结果。
     *
     * @param entries 当前模型里真实存在的指标的责任人
     * @param orphans 挂在已不存在指标上的记录
     */
    public record Review(
            List<Entry> entries,
            List<Entry> orphans
    ) {
        public Review {
            entries = entries == null ? List.of() : List.copyOf(entries);
            orphans = orphans == null ? List.of() : List.copyOf(orphans);
        }
    }

    /** 列出全部责任人记录，不涉及对账。 */
    public List<Entry> list() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT model_name, metric_name, owner, backup, sla, review_days,
                       description, rev, updated_by, updated_at
                FROM cairn_metric_owner
                ORDER BY model_name, metric_name
                """);
             ResultSet rs = ps.executeQuery()) {
            List<Entry> out = new ArrayList<>();
            while (rs.next()) {
                out.add(read(rs));
            }
            return out;
        }
    }

    /**
     * 与一组已发布模型对账。
     *
     * @param published 模型名 → 已解析的模型。**必须是已发布的** ——
     *                  草稿里的指标对查询端不存在，责任人挂在那上面没有意义
     */
    public Review reconcile(Map<String, SemanticModel> published) throws SQLException {
        List<Entry> entries = new ArrayList<>();
        List<Entry> orphans = new ArrayList<>();
        for (Entry e : list()) {
            SemanticModel m = published.get(e.modelName());
            if (m != null && m.metric(e.metricName()).isPresent()) {
                entries.add(e);
            } else {
                orphans.add(e);
            }
        }
        return new Review(entries, orphans);
    }

    /** 取一条。找不到返回空。 */
    public Optional<Entry> find(String modelName, String metricName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT model_name, metric_name, owner, backup, sla, review_days,
                       description, rev, updated_by, updated_at
                FROM cairn_metric_owner
                WHERE model_name = ? AND metric_name = ?
                """)) {
            ps.setString(1, modelName);
            ps.setString(2, metricName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    /**
     * 保存一条。不存在则插入，存在则更新（乐观锁）。
     *
     * @param expectedRev 更新时必填；插入时忽略
     * @throws ModelStore.ConflictException 有人先改了
     */
    public Entry save(String modelName, String metricName, String owner, String backup,
                      String sla, Integer reviewDays, String description,
                      Integer expectedRev, String by) throws SQLException {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        if (metricName == null || metricName.isBlank()) {
            throw new IllegalArgumentException("指标名不能为空");
        }
        if (reviewDays != null && reviewDays < 0) {
            throw new IllegalArgumentException("复核周期不能是负数");
        }

        // 一个字段都没填的记录不该存在。
        //
        // 「有记录」与「有人负责」在这张表里必须是同一件事 —— 否则
        // 「责任人 2/4」会虚高，而点开看那个指标写着「未指派」。
        // 那比没填更糟：它让覆盖率这个数不再可信。
        //
        // 不在这里静默删掉旧记录：用户清空表单的本意可能是「撤掉这个人」，
        // 也可能是「填错了先清掉」。两者都该由用户明确选择删除，
        // 而不是被一次保存悄悄执行。所以这里只拒绝。
        boolean allBlank = blankToNull(owner) == null
                && blankToNull(backup) == null
                && blankToNull(sla) == null
                && reviewDays == null
                && blankToNull(description) == null;
        if (allBlank) {
            throw new IllegalArgumentException(
                    "至少填一项：责任人、备用责任人、SLA、复核周期或备注。"
                            + "要撤掉这条记录请点删除。");
        }

        Optional<Entry> existing = find(modelName, metricName);
        if (existing.isEmpty()) {
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO cairn_metric_owner
                      (model_name, metric_name, owner, backup, sla, review_days,
                       description, rev, updated_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """, Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, modelName);
                ps.setString(2, metricName);
                ps.setString(3, blankToNull(owner));
                ps.setString(4, blankToNull(backup));
                ps.setString(5, blankToNull(sla));
                setNullableInt(ps, 6, reviewDays);
                ps.setString(7, blankToNull(description));
                ps.setString(8, by);
                ps.executeUpdate();
            }
            return find(modelName, metricName).orElseThrow();
        }

        Entry current = existing.get();
        if (expectedRev != null && expectedRev != current.rev()) {
            // 复用 ModelStore 的 ConflictException —— 前端对它的处理
            // 与模型编辑是同一条路径（409 + expectedRev/actualRev）。
            // 造第二个冲突类型会让前端多一条分支，而它们语义相同。
            throw new ModelStore.ConflictException(-1L, expectedRev, current.rev());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_metric_owner
                SET owner = ?, backup = ?, sla = ?, review_days = ?,
                    description = ?, rev = rev + 1, updated_by = ?
                WHERE model_name = ? AND metric_name = ? AND rev = ?
                """)) {
            ps.setString(1, blankToNull(owner));
            ps.setString(2, blankToNull(backup));
            ps.setString(3, blankToNull(sla));
            setNullableInt(ps, 4, reviewDays);
            ps.setString(5, blankToNull(description));
            ps.setString(6, by);
            ps.setString(7, modelName);
            ps.setString(8, metricName);
            ps.setInt(9, current.rev());
            if (ps.executeUpdate() == 0) {
                throw new ModelStore.ConflictException(-1L,
                        expectedRev == null ? current.rev() : expectedRev, -1);
            }
        }
        return find(modelName, metricName).orElseThrow();
    }

    /** 删掉一条。指标没责任人也是常见状态，所以删是正常操作。 */
    public boolean delete(String modelName, String metricName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                DELETE FROM cairn_metric_owner WHERE model_name = ? AND metric_name = ?
                """)) {
            ps.setString(1, modelName);
            ps.setString(2, metricName);
            return ps.executeUpdate() > 0;
        }
    }

    /** 按模型汇总。健康度与列表页用它，避免 N 次单查。 */
    public Map<String, List<Entry>> byModel() throws SQLException {
        Map<String, List<Entry>> out = new LinkedHashMap<>();
        for (Entry e : list()) {
            out.computeIfAbsent(e.modelName(), k -> new ArrayList<>()).add(e);
        }
        return out;
    }

    // ── 内部 ──

    private static Entry read(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("updated_at");
        // wasNull() 反映的是「**最近一次**读取的那一列」。
        // 必须紧跟 getInt 立刻问，隔几列之后再问就答的是别人的事 ——
        // 那会让「没设复核周期」被读成一个随机数。
        int days = rs.getInt("review_days");
        Integer reviewDays = rs.wasNull() ? null : days;
        return new Entry(
                rs.getString("model_name"),
                rs.getString("metric_name"),
                rs.getString("owner"),
                rs.getString("backup"),
                rs.getString("sla"),
                reviewDays,
                rs.getString("description"),
                rs.getInt("rev"),
                rs.getString("updated_by"),
                at == null ? null : at.toInstant());
    }

    private static void setNullableInt(PreparedStatement ps, int idx, Integer v)
            throws SQLException {
        if (v == null) {
            ps.setNull(idx, java.sql.Types.INTEGER);
        } else {
            ps.setInt(idx, v);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
