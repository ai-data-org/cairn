package com.liusongbo.cairn.web.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.tool.ModelHealth;
import com.liusongbo.cairn.web.entity.CairnHealthSnapshot;
import com.liusongbo.cairn.web.mapper.CairnHealthSnapshotMapper;
import org.springframework.transaction.annotation.Transactional;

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
 * <p>「变化」指三件事之一：可用性翻转、分数跨档位、失败集合变化。
 * 通知是「算出消息」而不是「发出去」，由调用方决定送达方式。
 * 快照持久化走 MyBatis-Plus（{@link CairnHealthSnapshotMapper}）。
 */
public class HealthWatch {

    private final CairnHealthSnapshotMapper snapshots;

    public HealthWatch(CairnHealthSnapshotMapper snapshots) {
        this.snapshots = snapshots;
    }

    /** 一次体检的完整结果。 */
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

    /** 一条需要播报的结论变化。 */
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
        BASELINE, BECAME_USABLE, BECAME_UNUSABLE, REGRESSED, IMPROVED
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
    @Transactional
    public Run run(Map<String, SemanticModel> published,
                   Function<SemanticModel, List<ModelLint.Finding>> lint) {
        Instant now = Instant.now();
        Map<String, Snapshot> previous = latestSnapshots();

        Map<String, ModelHealth.Health> results = new LinkedHashMap<>();
        List<Notification> notifications = new ArrayList<>();
        List<CairnHealthSnapshot> toWrite = new ArrayList<>();

        for (var e : published.entrySet()) {
            String name = e.getKey();
            ModelHealth.Health h = ModelHealth.of(e.getValue(),
                    lint == null ? List.of() : lint.apply(e.getValue()));
            results.put(name, h);

            Set<String> failing = new LinkedHashSet<>();
            h.failing().forEach(c -> failing.add(c.id()));

            Snapshot snap = new Snapshot(name, h.score(), h.blocking(), h.quality(), failing);
            CairnHealthSnapshot row = new CairnHealthSnapshot();
            row.setTakenAt(now);
            row.setModelName(name);
            row.setScore(h.score());
            row.setBlocking(h.blocking());
            row.setQuality(h.quality());
            row.setFailingIds(failing.isEmpty() ? null : String.join(",", failing));
            toWrite.add(row);

            Snapshot prev = previous.get(name);
            Notification n = compare(name, prev, snap, h);
            if (n != null) {
                notifications.add(n);
            }
        }

        for (CairnHealthSnapshot row : toWrite) {
            snapshots.insert(row);
        }
        return new Run(now, results, notifications);
    }

    /**
     * 比较两版结论，决定要不要播报。
     *
     * @return null 表示「不播报」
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
            if (Band.of(prev.score()) == Band.of(now.score())) {
                return null;
            }
        }

        boolean worse = now.score() < prev.score();
        if (!worse && Band.of(prev.score()) == Band.of(now.score())) {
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

    /** 一个模型的体检快照。 */
    record Snapshot(String model, int score, int blocking, int quality, Set<String> failing) {
    }

    /** 每个模型 recently 最新的一条快照（taken_at 最大）。 */
    private Map<String, Snapshot> latestSnapshots() {
        List<CairnHealthSnapshot> all = snapshots.selectList(
                new LambdaQueryWrapper<CairnHealthSnapshot>()
                        .select(CairnHealthSnapshot::getModelName,
                                CairnHealthSnapshot::getTakenAt,
                                CairnHealthSnapshot::getScore,
                                CairnHealthSnapshot::getBlocking,
                                CairnHealthSnapshot::getQuality,
                                CairnHealthSnapshot::getFailingIds)
                        .orderByDesc(CairnHealthSnapshot::getTakenAt));
        Map<String, Snapshot> out = new LinkedHashMap<>();
        for (CairnHealthSnapshot row : all) {
            String model = row.getModelName();
            if (out.containsKey(model) || model == null) {
                continue;
            }
            out.put(model, new Snapshot(model,
                    row.getScore() == null ? 0 : row.getScore(),
                    row.getBlocking() == null ? 0 : row.getBlocking(),
                    row.getQuality() == null ? 0 : row.getQuality(),
                    parseIds(row.getFailingIds())));
        }
        return out;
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
    public List<Map<String, Object>> history(String modelName, int days) {
        Instant since = Instant.now().minus(Duration.ofDays(Math.abs(days)));
        List<CairnHealthSnapshot> rows = snapshots.selectList(
                new LambdaQueryWrapper<CairnHealthSnapshot>()
                        .eq(CairnHealthSnapshot::getModelName, modelName)
                        .ge(CairnHealthSnapshot::getTakenAt, since)
                        .orderByAsc(CairnHealthSnapshot::getTakenAt));
        List<Map<String, Object>> out = new ArrayList<>();
        for (CairnHealthSnapshot r : rows) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("at", r.getTakenAt() == null ? null : r.getTakenAt().toString());
            row.put("score", r.getScore());
            row.put("blocking", r.getBlocking());
            row.put("quality", r.getQuality());
            out.add(row);
        }
        return out;
    }
}
