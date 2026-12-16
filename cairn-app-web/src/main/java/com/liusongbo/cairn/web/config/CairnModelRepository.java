package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.web.entity.CairnModel;
import com.liusongbo.cairn.web.entity.CairnModelRelease;
import com.liusongbo.cairn.web.entity.CairnModelVersion;
import com.liusongbo.cairn.web.mapper.CairnModelMapper;
import com.liusongbo.cairn.web.mapper.CairnModelReleaseMapper;
import com.liusongbo.cairn.web.mapper.CairnModelVersionMapper;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 模型与版本的 MyBatis-Plus 持久化（替代原 {@code ModelStore} 的手写 SQL）。
 *
 * <p>规则见 ADR-0010：版本不可变、乐观锁 rev、发布是切 PUBLISHED 指针、
 * 旧版本转 ARCHIVED 不删除、发布落一条 {@code cairn_model_release}。
 */
public class CairnModelRepository {

    private final CairnModelMapper models;
    private final CairnModelVersionMapper versions;
    private final CairnModelReleaseMapper releases;

    public CairnModelRepository(CairnModelMapper models,
                                CairnModelVersionMapper versions,
                                CairnModelReleaseMapper releases) {
        this.models = models;
        this.versions = versions;
        this.releases = releases;
    }

    // ── 模型 ──

    public record ModelSummary(long id, String name, String description) {
        static ModelSummary of(CairnModel m) {
            return new ModelSummary(m.getId(), m.getName(), m.getDescription());
        }
    }

    public record ModelStats(long versionCount, long draftCount,
                             Instant lastPublishedAt, String lastUpdatedBy) {
        public static ModelStats empty() {
            return new ModelStats(0, 0, null, null);
        }
    }

    /** 全部未废弃的模型，按名字排序。 */
    public List<ModelSummary> listModels() {
        return models.selectList(new LambdaQueryWrapper<CairnModel>()
                        .isNull(CairnModel::getDeletedAt)
                        .orderByAsc(CairnModel::getName))
                .stream().map(ModelSummary::of).toList();
    }

    public Optional<ModelSummary> findModelByName(String name) {
        CairnModel m = models.selectOne(new LambdaQueryWrapper<CairnModel>()
                .eq(CairnModel::getName, name)
                .isNull(CairnModel::getDeletedAt));
        return Optional.ofNullable(m).map(ModelSummary::of);
    }

    /**
     * 批量取统计：一次查询所有版本，在内存里按 model_id 聚合，避免列表页 N+1。
     *
     * <p>每个模型都有条目（哪怕没有版本）；lastUpdatedBy 取 updated_at 最新那条的
     * updated_by（不是字典序最大的名字）。
     */
    public Map<Long, ModelStats> statsByModelId() {
        Map<Long, ModelStats> out = new HashMap<>();
        for (var m : listModels()) {
            out.put(m.id(), ModelStats.empty());
        }
        List<CairnModelVersion> all = versions.selectList(
                new LambdaQueryWrapper<CairnModelVersion>()
                        .select(CairnModelVersion::getModelId,
                                CairnModelVersion::getStatus,
                                CairnModelVersion::getPublishedAt,
                                CairnModelVersion::getUpdatedAt,
                                CairnModelVersion::getUpdatedBy));
        Map<Long, long[]> counts = new HashMap<>();
        Map<Long, Instant> lastPublished = new HashMap<>();
        Map<Long, Instant> lastUpdated = new HashMap<>();
        Map<Long, String> lastUpdatedBy = new HashMap<>();
        for (var v : all) {
            long id = v.getModelId();
            long[] c = counts.computeIfAbsent(id, k -> new long[2]);
            c[0]++;
            if (v.getStatus() == CairnModelVersion.Status.DRAFT) {
                c[1]++;
            }
            if (v.getPublishedAt() != null) {
                Instant cur = lastPublished.get(id);
                if (cur == null || v.getPublishedAt().isAfter(cur)) {
                    lastPublished.put(id, v.getPublishedAt());
                }
            }
            Instant u = v.getUpdatedAt();
            Instant prev = lastUpdated.get(id);
            if (u != null && (prev == null || u.isAfter(prev))) {
                lastUpdated.put(id, u);
                lastUpdatedBy.put(id, v.getUpdatedBy());
            }
        }
        for (var e : counts.entrySet()) {
            if (out.containsKey(e.getKey())) {
                out.put(e.getKey(), new ModelStats(
                        e.getValue()[0], e.getValue()[1],
                        lastPublished.get(e.getKey()), lastUpdatedBy.get(e.getKey())));
            }
        }
        return out;
    }

    /** 合法模型名：字母开头，只含字母数字下划线短横，最长 64。 */
    public static void validateModelName(String name) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException(
                    "模型名必须以字母开头，只含字母数字下划线短横，最长 64");
        }
    }

    /** 建模型。名字格式不合法或重名抛 IllegalArgumentException。 */
    public long createModel(String name, String description) {
        validateModelName(name);
        if (models.selectCount(new LambdaQueryWrapper<CairnModel>()
                .eq(CairnModel::getName, name)) > 0) {
            throw new IllegalArgumentException("模型「" + name + "」已存在");
        }
        CairnModel m = new CairnModel();
        m.setName(name);
        m.setDescription(description);
        m.setCreatedAt(Instant.now());
        models.insert(m);
        return m.getId();
    }

    /** 软删除模型。不存在或已删抛 IllegalArgumentException。 */
    public void deleteModel(long modelId) {
        int n = models.update(null, new LambdaUpdateWrapper<CairnModel>()
                .eq(CairnModel::getId, modelId)
                .isNull(CairnModel::getDeletedAt)
                .set(CairnModel::getDeletedAt, Instant.now()));
        if (n == 0) {
            throw new IllegalArgumentException("模型不存在或已废弃：" + modelId);
        }
    }

    // ── 版本 ──

    /** 一个模型的全部版本，新到旧（version_no 降序）。 */
    public List<CairnModelVersion> listVersions(long modelId) {
        return versions.selectList(new LambdaQueryWrapper<CairnModelVersion>()
                .eq(CairnModelVersion::getModelId, modelId)
                .orderByDesc(CairnModelVersion::getVersionNo));
    }

    /** 当前生效的版本。没有发布过时为空。 */
    public Optional<CairnModelVersion> published(long modelId) {
        return Optional.ofNullable(versions.selectOne(new LambdaQueryWrapper<CairnModelVersion>()
                .eq(CairnModelVersion::getModelId, modelId)
                .eq(CairnModelVersion::getStatus, CairnModelVersion.Status.PUBLISHED)));
    }

    public Optional<CairnModelVersion> byId(long versionId) {
        return Optional.ofNullable(versions.selectById(versionId));
    }

    /** 每个模型当前已发布版本的快照（model → version），供 Provider / 搜索 / 血缘使用。 */
    public Map<String, CairnModelVersion> publishedByModelName() {
        Map<String, CairnModelVersion> out = new HashMap<>();
        for (var m : listModels()) {
            published(m.id()).ifPresent(v -> out.put(m.name(), v));
        }
        return out;
    }

    /** 新建草稿。会校验 doc 能加载成模型。 */
    public CairnModelVersion createDraft(long modelId, String doc, String by) {
        ModelDocuments.validate(doc);
        List<CairnModelVersion> existing = versions.selectList(
                new LambdaQueryWrapper<CairnModelVersion>()
                        .select(CairnModelVersion::getVersionNo)
                        .eq(CairnModelVersion::getModelId, modelId));
        int next = existing.stream()
                .mapToInt(v -> v.getVersionNo() == null ? 0 : v.getVersionNo())
                .max().orElse(0) + 1;
        Instant now = Instant.now();
        CairnModelVersion v = new CairnModelVersion();
        v.setModelId(modelId);
        v.setVersionNo(next);
        v.setStatus(CairnModelVersion.Status.DRAFT);
        v.setDoc(doc);
        v.setRev(1);
        v.setCreatedBy(by);
        v.setCreatedAt(now);
        v.setUpdatedBy(by);
        v.setUpdatedAt(now);
        versions.insert(v);
        return versions.selectById(v.getId());
    }

    /**
     * 更新草稿内容。乐观锁：expectedRev 与库里不一致抛 {@link OptimisticLockConflictException}。
     *
     * @throws IllegalStateException 不是草稿（已发布版本不可变）
     */
    public CairnModelVersion updateDraft(long versionId, String doc, int expectedRev, String by) {
        ModelDocuments.validate(doc);
        CairnModelVersion current = versions.selectById(versionId);
        if (current == null) {
            throw new IllegalArgumentException("版本不存在：" + versionId);
        }
        if (current.getStatus() != CairnModelVersion.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有草稿能改。这个版本是 " + current.getStatus()
                            + " —— 已发布的版本不可变（ADR-0010）");
        }
        int currentRev = current.getRev() == null ? 0 : current.getRev();
        if (currentRev != expectedRev) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, currentRev);
        }
        int n = versions.update(null, new LambdaUpdateWrapper<CairnModelVersion>()
                .eq(CairnModelVersion::getId, versionId)
                .eq(CairnModelVersion::getRev, expectedRev)
                .set(CairnModelVersion::getDoc, doc)
                .set(CairnModelVersion::getRev, expectedRev + 1)
                .set(CairnModelVersion::getUpdatedBy, by)
                .set(CairnModelVersion::getUpdatedAt, Instant.now()));
        if (n == 0) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, -1);
        }
        return versions.selectById(versionId);
    }

    /**
     * 发布：把版本切成 PUBLISHED，旧的 PUBLISHED 转 ARCHIVED，落一条发布记录。
     * 调用方需先校验 doc。
     */
    @Transactional
    public void publish(long versionId, String by, String note) {
        CairnModelVersion v = versions.selectById(versionId);
        if (v == null) {
            throw new IllegalArgumentException("版本不存在：" + versionId);
        }
        ModelDocuments.validate(v.getDoc());
        Instant now = Instant.now();
        versions.update(null, new LambdaUpdateWrapper<CairnModelVersion>()
                .eq(CairnModelVersion::getModelId, v.getModelId())
                .eq(CairnModelVersion::getStatus, CairnModelVersion.Status.PUBLISHED)
                .set(CairnModelVersion::getStatus, CairnModelVersion.Status.ARCHIVED)
                .set(CairnModelVersion::getUpdatedAt, now));
        versions.update(null, new LambdaUpdateWrapper<CairnModelVersion>()
                .eq(CairnModelVersion::getId, versionId)
                .set(CairnModelVersion::getStatus, CairnModelVersion.Status.PUBLISHED)
                .set(CairnModelVersion::getPublishedBy, by)
                .set(CairnModelVersion::getPublishedAt, now)
                .set(CairnModelVersion::getUpdatedAt, now));
        CairnModelRelease r = new CairnModelRelease();
        r.setModelId(v.getModelId());
        r.setVersionId(versionId);
        r.setReleasedBy(by);
        r.setReleasedAt(now);
        r.setNote(note);
        releases.insert(r);
    }

    /** 默认模型：没有 default 时建模型 + 一个占位草稿。幂等。 */
    public void ensureDefaultModel() {
        if (findModelByName("default").isPresent()) {
            return;
        }
        long id = createModel("default", "默认模型");
        createDraftCore(id, """
                version: "0.3.0.dev0"
                name: default
                description: 空模型，请在编辑器里补充数据集与指标
                datasets:
                  - name: placeholder
                    source: your_schema.your_table
                    primary_key: [id]
                    fields:
                      - name: id
                        expression: {sql: id}
                """, "system");
    }

    private void createDraftCore(long modelId, String doc, String by) {
        createDraft(modelId, doc, by);
    }
}
