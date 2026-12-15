package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.tool.ModelHealth;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * 定时体检：跑一遍健康度，与上次比，**只在结论变化时通知**。
 *
 * <h2>为什么不是「有变化就通知」</h2>
 *
 * <p>模型在被人编辑。把每个中间状态都播一遍，通知会变成噪音 ——
 * 而人对噪音的反应是关掉通知，于是真正该看的那条也一起被关掉。
 *
 * <p>所以这里定义「变化」为**三件事之一**：
 *
 * <ol>
 *   <li><b>能不能用翻转了</b>（阻断项从 0 变非 0，或反过来）——
 *       这是最要紧的一条，它意味着查询端的行为变了</li>
 *   <li><b>分数跨过了档位</b>（≥90 良好 / 70–89 需关注 / &lt;70 有问题）——
 *       差 1 分不值得播报，跨档位说明积累到了一定程度</li>
 *   <li><b>失败集合变了</b>（新出现了某类问题，或某类问题被修好）——
 *       「基数补齐了」「概念悬空了」是具体可行动的消息</li>
 * </ol>
 *
 * <p>分数在同一档位内小浮动、失败集合没变 —— 不通知。
 *
 * <h2>为什么通知是「算出消息」而不是「发出去」</h2>
 *
 * <p>这个产品不内置邮件/Slack 客户端。{@link Run#notifications()} 返回
 * 该播报的消息，由调用方（cron + 一个 webhook，或界面上的「未读体检提醒」）
 * 决定怎么送达。把发送方式钉死在这里，会让换一个通知渠道变成一次发版。
 */
public final class HealthWatch {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(HealthWatch.class);

    private final Connection conn;

    public HealthWatch(Connection conn) {
        this.conn = conn;
    }

    /**
     * 一次体检的完整结果。
     *
     * @param results       每个模型当前的健康度
     * @param notifications 需要播报的结论变化。**空表示「一切照旧」**
     */
    public record Run(
            Instant takenAt,
            Map<String, ModelHealth.Health> results,
            List<Notification> notifications
    ) {
        public Run {
            results = results == null ? Map.of() : Map.copyOf(results);
            notifications = notifications == null ? List.of() : List.copyOf(notifications);
        }
    }

    /**
     * 一条要播报的结论变化。
     *
     * @param kind        变化类型
     * @param model       模型名
     * @param previous    上次的分数。首次体检时为 -1
     * @param current     这次分数
     * @param addedFailing 新出现的问题 id
     * @param fixedFailing 修好的问题 id
     * @param message     给人看的一句话。**它必须是完整的** ——
     *                    通知渠道可能只展示这一行
     */
    public record Notification(
            Kind kind,
            String model,
            int previous,
            int current,
            List<String> addedFailing,
            List<String> fixedFailing,
            String message
    ) {
        public Notification {
            addedFailing = addedFailing == null ? List.of() : List.copyOf(addedFailing);
            fixedFailing = fixedFailing == null ? List.of() : List.copyOf(fixedFailing);
        }
    }

    public enum Kind {
        /** 首次体检 —— 没有「上次」，所以没有「变化」，但仍值得报一次基线。 */
        BASELINE,
        /** 从不可用变成可用。 */
        BECAME_USABLE,
        /** 从可用变成不可用。**最要紧的一类**。 */
        BECAME_UNUSABLE,
        /** 同档位内新增问题。 */
        REGRESSED,
        /** 同档位内修好了问题。 */
        IMPROVED
    }

    /** 档位。分数跨过它时才值得播报。 */
    public enum Band {
        GOOD, WATCH, BAD;

        public static Band of(int score) {
            if (score >= 90) {
                return GOOD;
            }
            return score >= 70 ? WATCH : BAD;
        }
    }

    /**
     * 跑一遍：体检所有已发布模型，写快照，算出需要播报的变化。
     *
     * @param published 模型名 → 已解析模型
     * @param lint      模型名 → 静态体检结果（含概念归属）。缺省表示不查概念
     */
    public Run run(Map<String, SemanticModel> published,
                   Function<SemanticModel, List<ModelLint.Finding>> lint)
            throws SQLException {
        Instant now = Instant.now();

        // 上次的结论：每个模型最近一次快照
        Map<String, Snapshot> previous = latestSnapshots();

        Map<String, ModelHealth.Health> results = new LinkedHashMap<>();
        List<Notification> notifications = new ArrayList<>();
        List<Snapshot> toWrite = new ArrayList<>();

        for (var e : published.entrySet()) {
            String name = e.getKey();
            ModelHealth.Health h = ModelHealth.of(e.getValue(),
                    lint == null ? List.of() : lint.apply(e.getValue()));
            results.put(name, h);

            Set<String> failing = new LinkedHashSet<>();
            h.failing().forEach(c -> failing.add(c.id()));

            Snapshot snap = new Snapshot(name, h.score(), h.blocking(), h.quality(),
                    failing);
            toWrite.add(snap);

            Snapshot prev = previous.get(name);
            Notification n = compare(name, prev, snap, h);
            if (n != null) {
                notifications.add(n);
            }
        }

        write(now, toWrite);
        return new Run(now, results, notifications);
    }

    /**
     * 比较两版结论，决定要不要播报。
     *
     * @return null 表示「不播报」—— 结论没变，或者只在小范围内浮动
     */
    static Notification compare(String model, Snapshot prev, Snapshot now,
                                ModelHealth.Health health) {
        if (prev == null) {
            return new Notification(Kind.BASELINE, model, -1, now.score(),
                    List.copyOf(now.failing()), List.of(),
                    "首次体检：" + model + " " + now.score() + " 分，"
                            + (health.usable() ? "可用" : "不可用（"
                            + now.blocking() + " 个阻断问题）"));
        }

        boolean wasUsable = prev.blocking() == 0;
        boolean isUsable = now.blocking() == 0;
        if (wasUsable != isUsable) {
            return new Notification(
                    isUsable ? Kind.BECAME_USABLE : Kind.BECAME_UNUSABLE,
                    model, prev.score(), now.score(),
                    difference(now.failing(), prev.failing()),
                    difference(prev.failing(), now.failing()),
                    isUsable
                            ? model + " 恢复可用（" + prev.score() + " → " + now.score() + " 分）"
                            : model + " 变成不可用：新增 " + now.blocking()
                            + " 个阻断问题，查询会被拒绝");
        }

        List<String> added = difference(now.failing(), prev.failing());
        List<String> fixed = difference(prev.failing(), now.failing());
        if (added.isEmpty() && fixed.isEmpty()) {
            // 失败集合没变 —— 分数只可能因为权重相同而完全一样。
            // 但仍要检查档位：理论上不可能，保留这条判断以防评分规则变化。
            if (Band.of(prev.score()) == Band.of(now.score())) {
                return null;
            }
        }

        boolean worse = now.score() < prev.score();
        if (!worse && Band.of(prev.score()) == Band.of(now.score())) {
            // 同档位内的改善不播报 —— 那是最典型的「每天多修一点」。
            // 全播的话，一个团队花两周把 72 分修到 88 分，会收到十四条通知。
            return null;
        }

        String msg = worse
                ? model + " 健康度下降：" + prev.score() + " → " + now.score()
                + " 分" + (added.isEmpty() ? "" : "，新增问题：" + String.join("、", added))
                : model + " 健康度改善：" + prev.score() + " → " + now.score()
                + " 分" + (fixed.isEmpty() ? "" : "，修好：" + String.join("、", fixed));
        return new Notification(worse ? Kind.REGRESSED : Kind.IMPROVED,
                model, prev.score(), now.score(), added, fixed, msg);
    }

    /** 在 {@code a} 里但不在 {@code b} 里的元素，保持顺序。 */
    private static List<String> difference(Set<String> a, Set<String> b) {
        List<String> out = new ArrayList<>();
        for (String s : a) {
            if (!b.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    // ── 快照读写 ──

    /** 一个模型的体检快照。 */
    record Snapshot(String model, int score, int blocking, int quality, Set<String> failing) {
    }

    private Map<String, Snapshot> latestSnapshots() throws SQLException {
        // 每个模型取 taken_at 最大的那一行。用窗口函数需要 MySQL 8 / H2，
        // 两者都支持 —— 但测试库里 H2 的 MySQL 模式对 ROW_NUMBER 也支持。
        // 这里用子查询更稳妥，且不必依赖窗口函数。
        Map<String, Snapshot> out = new LinkedHashMap<>();
        String sql = """
                SELECT s.model_name, s.score, s.blocking, s.quality, s.failing_ids
                FROM cairn_health_snapshot s
                JOIN (
                    SELECT model_name, MAX(taken_at) AS t
                    FROM cairn_health_snapshot GROUP BY model_name
                ) m ON m.model_name = s.model_name AND m.t = s.taken_at
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.put(rs.getString("model_name"), new Snapshot(
                        rs.getString("model_name"),
                        rs.getInt("score"),
                        rs.getInt("blocking"),
                        rs.getInt("quality"),
                        parseIds(rs.getString("failing_ids"))));
            }
        }
        return out;
    }

    private void write(Instant at, List<Snapshot> snaps) throws SQLException {
        if (snaps.isEmpty()) {
            return;
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_health_snapshot
                  (taken_at, model_name, score, blocking, quality, failing_ids)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            Timestamp ts = Timestamp.from(at);
            for (Snapshot s : snaps) {
                ps.setTimestamp(1, ts);
                ps.setString(2, s.model());
                ps.setInt(3, s.score());
                ps.setInt(4, s.blocking());
                ps.setInt(5, s.quality());
                ps.setString(6, s.failing().isEmpty() ? null : String.join(",", s.failing()));
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static Set<String> parseIds(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String s : raw.split(",")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    /**
     * 一次快照的历史。界面画趋势用。
     *
     * @param days 最近多少天
     */
    public List<Map<String, Object>> history(String modelName, int days) throws SQLException {
        Timestamp since = Timestamp.from(Instant.now().minus(Duration.ofDays(Math.abs(days))));
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT taken_at, score, blocking, quality
                FROM cairn_health_snapshot
                WHERE model_name = ? AND taken_at >= ?
                ORDER BY taken_at
                """)) {
            ps.setString(1, modelName);
            ps.setTimestamp(2, since);
            try (ResultSet rs = ps.executeQuery()) {
                List<Map<String, Object>> out = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("at", rs.getTimestamp("taken_at").toInstant().toString());
                    row.put("score", rs.getInt("score"));
                    row.put("blocking", rs.getInt("blocking"));
                    row.put("quality", rs.getInt("quality"));
                    out.add(row);
                }
                return out;
            }
        }
    }
}
