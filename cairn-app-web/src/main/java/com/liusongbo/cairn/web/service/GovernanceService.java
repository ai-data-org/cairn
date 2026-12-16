package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.ModelLint;
import com.liusongbo.cairn.spec.tool.ModelHealth;
import com.liusongbo.cairn.web.RequestValidationException;
import com.liusongbo.cairn.web.config.CairnCommentRepository;
import com.liusongbo.cairn.web.config.CairnMetricOwnerRepository;
import com.liusongbo.cairn.web.config.HealthWatch;
import com.liusongbo.cairn.web.entity.CairnComment;
import com.liusongbo.cairn.web.entity.CairnMetricOwner;
import com.liusongbo.cairn.web.dto.CommentCreateRequest;
import com.liusongbo.cairn.web.dto.OwnerSaveRequest;
import com.liusongbo.cairn.web.support.AdminSupport;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 治理：健康度、指标责任人、评论。 */
@Service
public class GovernanceService {

    private final PublishedModels publishedModels;
    private final CairnMetricOwnerRepository metricOwners;
    private final CairnCommentRepository comments;
    private final HealthWatch healthWatch;

    public GovernanceService(PublishedModels publishedModels, CairnMetricOwnerRepository metricOwners,
                             CairnCommentRepository comments, HealthWatch healthWatch) {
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
        var owners = metricOwners.reconcile(published);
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
            var review = metricOwners.reconcile(published);
            List<Map<String, Object>> arr = new ArrayList<>();
            review.entries().forEach(o -> arr.add(ownerJson(o)));
            List<Map<String, Object>> orphans = new ArrayList<>();
            review.orphans().forEach(o -> orphans.add(ownerJson(o)));
            out.put("owners", arr);
            out.put("orphans", orphans);
        } else {
            List<Map<String, Object>> arr = new ArrayList<>();
            metricOwners.list().forEach(o -> arr.add(ownerJson(o)));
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
        var saved = metricOwners.save(modelName, metricName,
                AdminSupport.optionalText(req.owner()),
                AdminSupport.optionalText(req.backup()),
                AdminSupport.optionalText(req.sla()),
                req.reviewDays(), AdminSupport.optionalText(req.description()),
                req.rev(), AdminSupport.textOr(req.by(), "anonymous"));
        return ownerJson(saved);
    }

    public Map<String, Object> deleteOwner(String model, String metric) {
        boolean removed = metricOwners.delete(model, metric);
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
        for (var c : comments.list(subject)) {
            arr.add(commentJson(c));
        }
        return AdminSupport.map("subject", subject, "comments", arr);
    }

    public Map<String, Object> addComment(CommentCreateRequest req) {
        String subject = AdminSupport.requireText(req.subject(), "subject");
        String body = AdminSupport.requireText(req.body(), "body");
        var saved = comments.add(subject, body,
                AdminSupport.textOr(req.author(), "anonymous"));
        return commentJson(saved);
    }

    public Map<String, Object> commentsForModel(String model) {
        if (model == null || model.isBlank()) {
            throw new RequestValidationException(400, "bad_request", "缺少 ?model=");
        }
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var c : comments.forModel(model)) {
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
}
