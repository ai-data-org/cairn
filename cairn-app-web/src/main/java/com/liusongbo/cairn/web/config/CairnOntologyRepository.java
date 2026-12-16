package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.web.entity.CairnModelVersion.Status;
import com.liusongbo.cairn.web.entity.CairnOntology;
import com.liusongbo.cairn.web.entity.CairnOntologyVersion;
import com.liusongbo.cairn.web.mapper.CairnOntologyMapper;
import com.liusongbo.cairn.web.mapper.CairnOntologyVersionMapper;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本体与版本的 MyBatis-Plus 持久化（替代原 {@code OntologyStore}）。
 *
 * <p>发布语义与模型一致：版本不可变、乐观锁、发布是切 PUBLISHED 指针、
 * 旧版本转 ARCHIVED。见 ADR-0014。
 */
public class CairnOntologyRepository {

    private final CairnOntologyMapper ontologies;
    private final CairnOntologyVersionMapper versions;

    public CairnOntologyRepository(CairnOntologyMapper ontologies,
                                   CairnOntologyVersionMapper versions) {
        this.ontologies = ontologies;
        this.versions = versions;
    }

    public record OntologySummary(long id, String name, String description) {
        static OntologySummary of(CairnOntology o) {
            return new OntologySummary(o.getId(), o.getName(), o.getDescription());
        }
    }

    public record OntologyStats(long versionCount, long draftCount,
                                Instant lastPublishedAt, String lastUpdatedBy,
                                long conceptCount) {
    }

    public List<OntologySummary> list() {
        return ontologies.selectList(new LambdaQueryWrapper<CairnOntology>()
                        .isNull(CairnOntology::getDeletedAt)
                        .orderByAsc(CairnOntology::getName))
                .stream().map(OntologySummary::of).toList();
    }

    public Optional<OntologySummary> findByName(String name) {
        CairnOntology o = ontologies.selectOne(new LambdaQueryWrapper<CairnOntology>()
                .eq(CairnOntology::getName, name)
                .isNull(CairnOntology::getDeletedAt));
        return Optional.ofNullable(o).map(OntologySummary::of);
    }

    /** 建本体。名字格式不合法或重名抛 IllegalArgumentException。 */
    public long create(String name, String description) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException(
                    "本体名必须以字母开头，只含字母数字下划线短横，最长 64");
        }
        if (ontologies.selectCount(new LambdaQueryWrapper<CairnOntology>()
                .eq(CairnOntology::getName, name)) > 0) {
            throw new IllegalArgumentException("本体「" + name + "」已存在");
        }
        CairnOntology o = new CairnOntology();
        o.setName(name);
        o.setDescription(description);
        o.setCreatedAt(Instant.now());
        ontologies.insert(o);
        return o.getId();
    }

    /**
     * 批量取统计：一次查所有版本，在内存里按 ontology_id 聚合。
     * 概念数只解析已发布版本（草稿不解析）。
     */
    public Map<Long, OntologyStats> statsByOntologyId() {
        Map<Long, OntologyStats> out = new HashMap<>();
        List<OntologySummary> all = list();
        for (var o : all) {
            out.put(o.id(), new OntologyStats(0, 0, null, null, 0));
        }
        List<CairnOntologyVersion> allVersions = versions.selectList(
                new LambdaQueryWrapper<CairnOntologyVersion>());
        Map<Long, long[]> counts = new HashMap<>();
        Map<Long, Instant> lastPublished = new HashMap<>();
        Map<Long, Instant> lastUpdated = new HashMap<>();
        Map<Long, String> lastUpdatedBy = new HashMap<>();
        Map<Long, String> publishedDoc = new HashMap<>();
        for (var v : allVersions) {
            long id = v.getOntologyId();
            long[] c = counts.computeIfAbsent(id, k -> new long[2]);
            c[0]++;
            if (v.getStatus() == Status.DRAFT) {
                c[1]++;
            }
            if (v.getPublishedAt() != null) {
                Instant cur = lastPublished.get(id);
                if (cur == null || v.getPublishedAt().isAfter(cur)) {
                    lastPublished.put(id, v.getPublishedAt());
                }
            }
            if (v.getStatus() == Status.PUBLISHED) {
                publishedDoc.put(id, v.getDoc());
            }
            Instant u = v.getUpdatedAt();
            Instant prev = lastUpdated.get(id);
            if (u != null && (prev == null || u.isAfter(prev))) {
                lastUpdated.put(id, u);
                lastUpdatedBy.put(id, v.getUpdatedBy());
            }
        }
        for (var e : counts.entrySet()) {
            long id = e.getKey();
            if (!out.containsKey(id)) {
                continue;
            }
            long concepts = 0;
            String doc = publishedDoc.get(id);
            if (doc != null) {
                try {
                    concepts = OntologyDocuments.toOntology(doc).concepts().size();
                } catch (RuntimeException ignored) {
                    // 解析不了就当 0 —— 列表页不该因为一份坏文档整页报错
                }
            }
            out.put(id, new OntologyStats(
                    e.getValue()[0], e.getValue()[1],
                    lastPublished.get(id), lastUpdatedBy.get(id), concepts));
        }
        return out;
    }

    /**
     * 最近发布的本体 —— 生效的那一个。规则见 ADR-0020：
     * 按 published_at 降序，同一时刻按名字升序，保证运行时发布与重启后选择一致。
     */
    public Optional<OntologySummary> latestPublished() {
        List<OntologySummary> all = list();
        record Candidate(OntologySummary summary, Instant publishedAt) {
        }
        Candidate best = null;
        for (var o : all) {
            Optional<CairnOntologyVersion> pub = Optional.ofNullable(
                    versions.selectOne(new LambdaQueryWrapper<CairnOntologyVersion>()
                            .eq(CairnOntologyVersion::getOntologyId, o.id())
                            .eq(CairnOntologyVersion::getStatus, Status.PUBLISHED)));
            if (pub.isEmpty()) {
                continue;
            }
            Instant at = pub.get().getPublishedAt();
            if (best == null
                    || (at != null && (best.publishedAt() == null || at.isAfter(best.publishedAt())))
                    || (at != null && best.publishedAt() != null && at.equals(best.publishedAt())
                        && o.name().compareTo(best.summary().name()) < 0)) {
                best = new Candidate(o, at);
            }
        }
        return best == null ? Optional.empty() : Optional.of(best.summary());
    }

    public List<CairnOntologyVersion> versions(long ontologyId) {
        return versions.selectList(new LambdaQueryWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getOntologyId, ontologyId)
                .orderByDesc(CairnOntologyVersion::getVersionNo));
    }

    public Optional<CairnOntologyVersion> published(long ontologyId) {
        return Optional.ofNullable(versions.selectOne(new LambdaQueryWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getOntologyId, ontologyId)
                .eq(CairnOntologyVersion::getStatus, Status.PUBLISHED)));
    }

    public Optional<CairnOntologyVersion> versionById(long id) {
        return Optional.ofNullable(versions.selectById(id));
    }

    /** 新建草稿。会校验 doc 能加载成本体。 */
    public CairnOntologyVersion createDraft(long ontologyId, String doc, String by) {
        OntologyDocuments.validate(doc);
        List<CairnOntologyVersion> existing = versions.selectList(
                new LambdaQueryWrapper<CairnOntologyVersion>()
                        .select(CairnOntologyVersion::getVersionNo)
                        .eq(CairnOntologyVersion::getOntologyId, ontologyId));
        int next = existing.stream()
                .mapToInt(v -> v.getVersionNo() == null ? 0 : v.getVersionNo())
                .max().orElse(0) + 1;
        Instant now = Instant.now();
        CairnOntologyVersion v = new CairnOntologyVersion();
        v.setOntologyId(ontologyId);
        v.setVersionNo(next);
        v.setStatus(Status.DRAFT);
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
     * 更新草稿。乐观锁；非草稿抛 IllegalStateException。
     */
    public CairnOntologyVersion updateDraft(long versionId, String doc, int expectedRev, String by) {
        OntologyDocuments.validate(doc);
        CairnOntologyVersion cur = versions.selectById(versionId);
        if (cur == null) {
            throw new IllegalArgumentException("本体版本不存在：" + versionId);
        }
        if (cur.getStatus() != Status.DRAFT) {
            throw new IllegalStateException(
                    "只有草稿能改。这个版本是 " + cur.getStatus() + " —— 已发布的版本不可变");
        }
        int currentRev = cur.getRev() == null ? 0 : cur.getRev();
        if (currentRev != expectedRev) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, currentRev);
        }
        int n = versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getId, versionId)
                .eq(CairnOntologyVersion::getRev, expectedRev)
                .set(CairnOntologyVersion::getDoc, doc)
                .set(CairnOntologyVersion::getRev, expectedRev + 1)
                .set(CairnOntologyVersion::getUpdatedBy, by)
                .set(CairnOntologyVersion::getUpdatedAt, Instant.now()));
        if (n == 0) {
            throw OptimisticLockConflictException.version(versionId, expectedRev, -1);
        }
        return versions.selectById(versionId);
    }

    /**
     * 废弃本体（软删除）。正在生效的本体不能删 —— 删掉会让按概念筛选静默不展开子类型。
     */
    public void delete(long ontologyId, Long activeOntologyId) {
        if (activeOntologyId != null && activeOntologyId == ontologyId) {
            throw new IllegalArgumentException(
                    "这个本体正在生效，不能删除 —— 删掉会让按概念筛选静默不展开子类型。"
                            + "请先发布另一个本体顶替它。");
        }
        int n = ontologies.update(null, new LambdaUpdateWrapper<CairnOntology>()
                .eq(CairnOntology::getId, ontologyId)
                .isNull(CairnOntology::getDeletedAt)
                .set(CairnOntology::getDeletedAt, Instant.now()));
        if (n == 0) {
            throw new IllegalArgumentException("本体不存在或已废弃：" + ontologyId);
        }
    }

    /** 发布：旧 PUBLISHED → ARCHIVED，目标 → PUBLISHED，记录发布人与时间。 */
    @Transactional
    public void publish(long versionId, String by) {
        CairnOntologyVersion v = versions.selectById(versionId);
        if (v == null) {
            throw new IllegalArgumentException("本体版本不存在：" + versionId);
        }
        OntologyDocuments.validate(v.getDoc());
        Instant now = Instant.now();
        versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getOntologyId, v.getOntologyId())
                .eq(CairnOntologyVersion::getStatus, Status.PUBLISHED)
                .set(CairnOntologyVersion::getStatus, Status.ARCHIVED)
                .set(CairnOntologyVersion::getUpdatedAt, now));
        versions.update(null, new LambdaUpdateWrapper<CairnOntologyVersion>()
                .eq(CairnOntologyVersion::getId, versionId)
                .set(CairnOntologyVersion::getStatus, Status.PUBLISHED)
                .set(CairnOntologyVersion::getPublishedBy, by)
                .set(CairnOntologyVersion::getPublishedAt, now)
                .set(CairnOntologyVersion::getUpdatedAt, now));
    }
}
