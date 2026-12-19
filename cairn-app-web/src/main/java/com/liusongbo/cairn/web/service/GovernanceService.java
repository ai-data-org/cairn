package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.spec.tool.ModelHealth;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.web.entity.CairnComment;
import com.liusongbo.cairn.web.entity.CairnMetricOwner;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.mapper.CairnCommentMapper;
import com.liusongbo.cairn.web.mapper.CairnMetricOwnerMapper;
import com.liusongbo.cairn.web.dto.CommentCreateRequest;
import com.liusongbo.cairn.web.dto.OwnerSaveRequest;
import com.liusongbo.cairn.web.util.AdminSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 治理：健康度、指标责任人、评论。 */
@Service
public class GovernanceService {

    private static final int MAX_COMMENT_BODY = 4000;
    private static final int MAX_COMMENT_AUTHOR = 128;

    private final PublishedModels publishedModels;
    private final CairnMetricOwnerMapper metricOwners;
    private final CairnCommentMapper comments;
    private final HealthWatch healthWatch;

    public GovernanceService(PublishedModels publishedModels, CairnMetricOwnerMapper metricOwners,
                             CairnCommentMapper comments, HealthWatch healthWatch) {
        this.publishedModels = publishedModels;
        this.metricOwners = metricOwners;
        this.comments = comments;
        this.healthWatch = healthWatch;
    }

    // ────────────────────────────────────────────────────────
    // 健康度
    // ────────────────────────────────────────────────────────

    public Map<String, Object> healthAll() {
        var published = publishedModels.all();
        var owners = reconcileOwners(published);
        Instant now = Instant.now();

        List<Map<String, Object>> models = new ArrayList<>();
        int totalScore = 0;
        int usable = 0;
        int unhealthy = 0;

        for (var e : published.entrySet()) {
            String name = e.getKey();
            var findings = publishedModels.lintOf(e.getValue());
            var h = ModelHealth.of(e.getValue(), findings);
            totalScore += h.score();
            if (h.usable()) {
                usable++;
            } else {
                unhealthy++;
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", name);
            healthJson(m, h);

            long metricCount = e.getValue().metrics().size();
            long covered = owners.entries().stream()
                    .filter(o -> o.getModelName().equals(name))
                    .filter(o -> e.getValue().metric(o.getMetricName()).isPresent())
                    .count();
            m.put("metricCount", metricCount);
            m.put("metricsWithOwner", covered);

            List<Map<String, Object>> metrics = new ArrayList<>();
            for (var metric : e.getValue().metrics().values()) {
                Map<String, Object> mo = new LinkedHashMap<>();
                mo.put("name", metric.name());
                if (metric.description() != null) {
                    mo.put("description", metric.description());
                }
                metrics.add(mo);
            }
            m.put("metrics", metrics);

            long overdue = owners.entries().stream()
                    .filter(o -> o.getModelName().equals(name))
                    .filter(o -> o.reviewOverdue(now))
                    .count();
            m.put("ownersOverdue", overdue);

            models.add(m);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("modelCount", published.size());
        summary.put("usable", usable);
        summary.put("unusable", unhealthy);
        summary.put("averageScore",
                published.isEmpty() ? 100
                        : Math.round(totalScore * 1.0 / published.size()));
        summary.put("orphanOwners", owners.orphans().size());

        List<Map<String, Object>> orphans = new ArrayList<>();
        for (var o : owners.orphans()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("model", o.getModelName());
            n.put("metric", o.getMetricName());
            if (o.getOwner() != null) {
                n.put("owner", o.getOwner());
            }
            orphans.add(n);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", models);
        out.put("summary", summary);
        out.put("orphans", orphans);
        return out;
    }

    private static void healthJson(Map<String, Object> parent, ModelHealth.Health h) {
        parent.put("score", h.score());
        parent.put("usable", h.usable());
        parent.put("blocking", h.blocking());
        parent.put("quality", h.quality());
        List<Map<String, Object>> checks = new ArrayList<>();
        for (var c : h.checks()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", c.id());
            o.put("title", c.title());
            o.put("why", c.why());
            o.put("pass", c.pass());
            o.put("weight", c.weight());
            o.put("severity", c.severity().name());
            o.put("detail", c.detail());
            checks.add(o);
        }
        parent.put("checks", checks);
    }

    public Map<String, Object> healthRun() {
        var published = publishedModels.all();
        var run = healthWatch.run(published, publishedModels::lintOf);

        List<Map<String, Object>> results = new ArrayList<>();
        Map<String, Object> resultMap = new LinkedHashMap<>();
        for (var e : run.results().entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            healthJson(m, e.getValue());
            resultMap.put(e.getKey(), m);
        }
        List<Map<String, Object>> notes = new ArrayList<>();
        for (var n : run.notifications()) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("kind", n.kind().name());
            o.put("model", n.model());
            o.put("previous", n.previous());
            o.put("current", n.current());
            o.put("message", n.message());
            o.put("addedFailing", n.addedFailing());
            o.put("fixedFailing", n.fixedFailing());
            notes.add(o);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("takenAt", run.takenAt().toString());
        out.put("results", resultMap);
        out.put("notifications", notes);
        out.put("notified", run.notifications().size());
        return out;
    }

    public Map<String, Object> healthHistory(String model, Integer days) {
        if (model == null || model.isBlank()) {
            throw new RequestValidationException(400, "bad_request", "缺少 ?model=");
        }
        int d = days == null ? 30 : days;
        List<Map<String, Object>> points = new ArrayList<>();
        for (var row : healthWatch.history(model, d)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("at", String.valueOf(row.get("at")));
            p.put("score", row.get("score"));
            p.put("blocking", row.get("blocking"));
            p.put("quality", row.get("quality"));
            points.add(p);
        }
        return AdminSupport.map("model", model, "points", points);
    }

    // ────────────────────────────────────────────────────────
    // 责任人
    // ────────────────────────────────────────────────────────

    public Map<String, Object> listOwners(boolean reconcile) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (reconcile) {
            var published = publishedModels.all();
            var review = reconcileOwners(published);
            List<Map<String, Object>> arr = new ArrayList<>();
            review.entries().forEach(o -> arr.add(ownerJson(o)));
            List<Map<String, Object>> orphans = new ArrayList<>();
            review.orphans().forEach(o -> orphans.add(ownerJson(o)));
            out.put("owners", arr);
            out.put("orphans", orphans);
        } else {
            List<Map<String, Object>> arr = new ArrayList<>();
            listOwners().forEach(o -> arr.add(ownerJson(o)));
            out.put("owners", arr);
            out.put("orphans", List.of());
        }
        return out;
    }

    private static Map<String, Object> ownerJson(CairnMetricOwner o) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("model", o.getModelName());
        n.put("metric", o.getMetricName());
        AdminSupport.putIfNotNull(n, "owner", o.getOwner());
        AdminSupport.putIfNotNull(n, "backup", o.getBackup());
        AdminSupport.putIfNotNull(n, "sla", o.getSla());
        AdminSupport.putIfNotNull(n, "reviewDays", o.getReviewDays());
        AdminSupport.putIfNotNull(n, "description", o.getDescription());
        n.put("rev", o.getRev());
        AdminSupport.putIfNotNull(n, "updatedBy", o.getUpdatedBy());
        if (o.getUpdatedAt() != null) {
            n.put("updatedAt", o.getUpdatedAt().toString());
            n.put("overdue", o.reviewOverdue(Instant.now()));
        }
        return n;
    }

    @Transactional
    public Map<String, Object> saveOwner(OwnerSaveRequest req) {
        String modelName = AdminSupport.requireText(req.model(), "model");
        String metricName = AdminSupport.requireText(req.metric(), "metric");
        var published = publishedModels.all();
        var model = published.get(modelName);
        if (model == null) {
            throw new RequestValidationException(404, "not_found",
                    "没有已发布的模型「" + modelName + "」。责任人只能挂在生效的指标上。");
        }
        if (model.metric(metricName).isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("available", new TreeSet<>(model.metrics().keySet()));
            throw new RequestValidationException(400, "unknown_metric",
                    "模型「" + modelName + "」里没有指标「" + metricName + "」。", details);
        }
        var saved = saveOwnerRow(modelName, metricName,
                AdminSupport.optionalText(req.owner()),
                AdminSupport.optionalText(req.backup()),
                AdminSupport.optionalText(req.sla()),
                req.reviewDays(), AdminSupport.optionalText(req.description()),
                req.rev(), CairnIamSupport.actorOr(req.by(), "anonymous"));
        return ownerJson(saved);
    }

    public Map<String, Object> deleteOwner(String model, String metric) {
        boolean removed = deleteOwnerRow(model, metric);
        if (!removed) {
            throw new RequestValidationException(404, "not_found", "没有这条责任人记录");
        }
        return AdminSupport.map("status", "ok");
    }

    // ────────────────────────────────────────────────────────
    // 评论
    // ────────────────────────────────────────────────────────

    public Map<String, Object> listComments(String subject) {
        if (subject == null || subject.isBlank()) {
            throw new RequestValidationException(400, "bad_request",
                    "缺少 ?subject=（model:<名> / metric:<模型>.<指标> / version:<id>）");
        }
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var c : listCommentsDb(subject)) {
            arr.add(commentJson(c));
        }
        return AdminSupport.map("subject", subject, "comments", arr);
    }

    public Map<String, Object> addComment(CommentCreateRequest req) {
        String subject = AdminSupport.requireText(req.subject(), "subject");
        String body = AdminSupport.requireText(req.body(), "body");
        var saved = saveComment(subject, body,
                CairnIamSupport.actorOr(req.author(), "anonymous"));
        return commentJson(saved);
    }

    public Map<String, Object> commentsForModel(String model) {
        if (model == null || model.isBlank()) {
            throw new RequestValidationException(400, "bad_request", "缺少 ?model=");
        }
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var c : commentsForModelDb(model)) {
            arr.add(commentJson(c));
        }
        return AdminSupport.map("model", model, "comments", arr);
    }

    private static Map<String, Object> commentJson(CairnComment c) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", c.getId());
        o.put("subject", c.getSubject());
        o.put("body", c.getBody());
        o.put("author", c.getAuthor());
        o.put("at", c.getCreatedAt().toString());
        return o;
    }

    // ────────────────────────────────────────────────────────
    // 持久化（Mapper 直连）
    // ────────────────────────────────────────────────────────

    /** 对账结果：当前模型里真实存在的指标责任人 + 孤儿。 */
    private record OwnerReview(List<CairnMetricOwner> entries, List<CairnMetricOwner> orphans) {
        OwnerReview {
            entries = entries == null ? List.of() : List.copyOf(entries);
            orphans = orphans == null ? List.of() : List.copyOf(orphans);
        }
    }

    private List<CairnMetricOwner> listOwners() {
        return metricOwners.selectList(new LambdaQueryWrapper<CairnMetricOwner>()
                .orderByAsc(CairnMetricOwner::getModelName)
                .orderByAsc(CairnMetricOwner::getMetricName));
    }

    private OwnerReview reconcileOwners(Map<String, SemanticModel> published) {
        List<CairnMetricOwner> entries = new ArrayList<>();
        List<CairnMetricOwner> orphans = new ArrayList<>();
        for (CairnMetricOwner e : listOwners()) {
            SemanticModel m = published.get(e.getModelName());
            if (m != null && m.metric(e.getMetricName()).isPresent()) {
                entries.add(e);
            } else {
                orphans.add(e);
            }
        }
        return new OwnerReview(entries, orphans);
    }

    private java.util.Optional<CairnMetricOwner> findOwner(String modelName, String metricName) {
        return java.util.Optional.ofNullable(metricOwners.selectOne(
                new LambdaQueryWrapper<CairnMetricOwner>()
                        .eq(CairnMetricOwner::getModelName, modelName)
                        .eq(CairnMetricOwner::getMetricName, metricName)));
    }

    private CairnMetricOwner saveOwnerRow(String modelName, String metricName, String owner,
                                          String backup, String sla, Integer reviewDays,
                                          String description, Integer expectedRev, String by) {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("模型名不能为空");
        }
        if (metricName == null || metricName.isBlank()) {
            throw new IllegalArgumentException("指标名不能为空");
        }
        if (reviewDays != null && reviewDays < 0) {
            throw new IllegalArgumentException("复核周期不能是负数");
        }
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
        var existing = findOwner(modelName, metricName);
        Instant now = Instant.now();
        if (existing.isEmpty()) {
            CairnMetricOwner row = new CairnMetricOwner();
            row.setModelName(modelName);
            row.setMetricName(metricName);
            row.setOwner(blankToNull(owner));
            row.setBackup(blankToNull(backup));
            row.setSla(blankToNull(sla));
            row.setReviewDays(reviewDays);
            row.setDescription(blankToNull(description));
            row.setRev(1);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            metricOwners.insert(row);
            return findOwner(modelName, metricName).orElseThrow();
        }
        CairnMetricOwner current = existing.get();
        int currentRev = current.getRev() == null ? 0 : current.getRev();
        if (expectedRev != null && expectedRev != currentRev) {
            throw OptimisticLockConflictException.version(-1L, expectedRev, currentRev);
        }
        int n = metricOwners.update(null, new LambdaUpdateWrapper<CairnMetricOwner>()
                .eq(CairnMetricOwner::getModelName, modelName)
                .eq(CairnMetricOwner::getMetricName, metricName)
                .eq(CairnMetricOwner::getRev, currentRev)
                .set(CairnMetricOwner::getOwner, blankToNull(owner))
                .set(CairnMetricOwner::getBackup, blankToNull(backup))
                .set(CairnMetricOwner::getSla, blankToNull(sla))
                .set(CairnMetricOwner::getReviewDays, reviewDays)
                .set(CairnMetricOwner::getDescription, blankToNull(description))
                .set(CairnMetricOwner::getRev, currentRev + 1)
                .set(CairnMetricOwner::getUpdatedBy, by)
                .set(CairnMetricOwner::getUpdatedAt, now));
        if (n == 0) {
            throw OptimisticLockConflictException.version(-1L,
                    expectedRev == null ? currentRev : expectedRev, -1);
        }
        return findOwner(modelName, metricName).orElseThrow();
    }

    private boolean deleteOwnerRow(String modelName, String metricName) {
        return metricOwners.delete(new LambdaQueryWrapper<CairnMetricOwner>()
                .eq(CairnMetricOwner::getModelName, modelName)
                .eq(CairnMetricOwner::getMetricName, metricName)) > 0;
    }

    private List<CairnComment> listCommentsDb(String rawSubject) {
        Subject subject = Subject.parse(rawSubject);
        return comments.selectList(new LambdaQueryWrapper<CairnComment>()
                .eq(CairnComment::getSubject, subject.serialize())
                .orderByAsc(CairnComment::getCreatedAt)
                .orderByAsc(CairnComment::getId));
    }

    private CairnComment saveComment(String rawSubject, String body, String author) {
        Subject subject = Subject.parse(rawSubject);
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("评论内容不能为空");
        }
        if (body.length() > MAX_COMMENT_BODY) {
            throw new IllegalArgumentException(
                    "评论太长（" + body.length() + " 字，上限 " + MAX_COMMENT_BODY + "）。"
                            + "长文请写进模型说明或目标文档。");
        }
        String who = author == null || author.isBlank() ? "anonymous" : author.trim();
        if (who.length() > MAX_COMMENT_AUTHOR) {
            throw new IllegalArgumentException("作者名太长");
        }
        CairnComment row = new CairnComment();
        row.setSubject(subject.serialize());
        row.setBody(body);
        row.setAuthor(who);
        row.setCreatedAt(Instant.now());
        comments.insert(row);
        return comments.selectById(row.getId());
    }

    private List<CairnComment> commentsForModelDb(String modelName) {
        String modelSubject = "model:" + modelName;
        String metricPrefix = "metric:" + modelName + ".";
        return comments.selectList(new LambdaQueryWrapper<CairnComment>()
                        .and(w -> w.eq(CairnComment::getSubject, modelSubject)
                                .or().likeRight(CairnComment::getSubject, "metric:" + modelName))
                        .orderByAsc(CairnComment::getCreatedAt)
                        .orderByAsc(CairnComment::getId))
                .stream()
                .filter(c -> modelSubject.equals(c.getSubject())
                        || (c.getSubject() != null && c.getSubject().startsWith(metricPrefix)))
                .toList();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * 评论对象。三种前缀：
     * <ul>
     *   <li>{@code model:<name>} —— 整个模型</li>
     *   <li>{@code metric:<model>.<metric>} —— 某个指标</li>
     *   <li>{@code version:<id>} —— 某个版本</li>
     * </ul>
     */
    private record Subject(Type type, String model, String metric, Long versionId) {

        enum Type { MODEL, METRIC, VERSION }

        /** 严格解析：拼错的主体串必须拒绝，不能尽力而为。 */
        static Subject parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("评论对象不能为空");
            }
            String s = raw.trim();
            int colon = s.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException(
                        "评论对象格式不对：应为 model:<名> / metric:<模型>.<指标> / version:<id>");
            }
            String kind = s.substring(0, colon);
            String rest = s.substring(colon + 1);
            if (rest.isBlank()) {
                throw new IllegalArgumentException("评论对象缺少名字：" + s);
            }
            return switch (kind) {
                case "model" -> new Subject(Type.MODEL, rest, null, null);
                case "metric" -> {
                    // 按第一个点切：模型名是标识符不含点，指标名里可能有
                    int dot = rest.indexOf('.');
                    if (dot <= 0 || dot == rest.length() - 1) {
                        throw new IllegalArgumentException(
                                "指标评论对象应为 metric:<模型>.<指标>，收到：" + s);
                    }
                    yield new Subject(Type.METRIC, rest.substring(0, dot),
                            rest.substring(dot + 1), null);
                }
                case "version" -> {
                    long id;
                    try {
                        id = Long.parseLong(rest);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("版本 id 不是数字：" + rest);
                    }
                    yield new Subject(Type.VERSION, null, null, id);
                }
                default -> throw new IllegalArgumentException(
                        "未知的评论对象类型：" + kind + "（只支持 model / metric / version）");
            };
        }

        String serialize() {
            return switch (type) {
                case MODEL -> "model:" + model;
                case METRIC -> "metric:" + model + "." + metric;
                case VERSION -> "version:" + versionId;
            };
        }
    }

}
