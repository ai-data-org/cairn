package com.cairn.runtime.config;

import com.cairn.ontology.OssieOntologyDocument;
import com.cairn.ontology.Ontology;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 本体的存储。见 ADR-0014。
 *
 * <h2>与 {@link ModelStore} 的关系</h2>
 *
 * <p>两套表、两套版本、独立的发布指针。**刻意不做成通用的「文档」抽象** ——
 * 它们的校验规则（模型要能编译、本体要无环）与影响面完全不同，
 * 抽象成一个泛型会让每处调用都要判断「这是哪种文档」。
 *
 * <h2>发布语义与模型一致</h2>
 *
 * <p>版本不可变、乐观锁、发布是切指针、旧的转 ARCHIVED。
 * 这些性质在模型那边已经论证过（ADR-0010），这里沿用 ——
 * 用户在两处不该遇到两套规则。
 */
public final class OntologyStore {

    private final Connection conn;

    public OntologyStore(Connection conn) {
        this.conn = conn;
    }

    // ────────────────────────────────────────────────────────
    // 本体
    // ────────────────────────────────────────────────────────

    public record OntologySummary(long id, String name, String description) {
    }

    public record OntologyVersion(
            long id, long ontologyId, int versionNo,
            ModelVersion.Status status, String doc, int rev,
            String createdBy, String updatedBy
    ) {
        public boolean isPublished() {
            return status == ModelVersion.Status.PUBLISHED;
        }
    }

    public List<OntologySummary> list() throws SQLException {
        List<OntologySummary> out = new ArrayList<>();
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT id, name, description FROM cairn_ontology "
                     + "WHERE deleted_at IS NULL ORDER BY name")) {
            while (rs.next()) {
                out.add(new OntologySummary(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        return out;
    }

    /**
     * 一个本体的统计。见 {@code ModelStore.ModelStats} 的说明 ——
     * 本体多出来的是「概念数」，那是它最有意义的量。
     *
     * @param conceptCount 生效版本里的概念数。未发布时为 0
     */
    public record OntologyStats(long versionCount, long draftCount,
                                java.sql.Timestamp lastPublishedAt,
                                String lastUpdatedBy, long conceptCount) {
    }

    /**
     * 批量取统计：一次聚合查询，避免列表页 N+1。
     *
     * <p>概念数需要解析 YAML，这里**只对已发布版本解析**（每个本体最多一份），
     * 草稿不解析 —— 列表页不该为了一个数字去解析所有草稿。
     */
    public Map<Long, OntologyStats> statsByOntologyId() throws SQLException {
        Map<Long, OntologyStats> out = new HashMap<>();
        // 每个本体都要有条目，哪怕没有版本 —— 见 ModelStore 的同名方法
        for (var o : list()) {
            out.put(o.id(), new OntologyStats(0, 0, null, null, 0));
        }
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT ontology_id,
                            COUNT(*) AS version_count,
                            SUM(CASE WHEN status = 'DRAFT' THEN 1 ELSE 0 END) AS draft_count,
                            MAX(published_at) AS last_published_at
                     FROM cairn_ontology_version
                     GROUP BY ontology_id
                     """)) {
            while (rs.next()) {
                out.put(rs.getLong("ontology_id"), new OntologyStats(
                        rs.getLong("version_count"), rs.getLong("draft_count"),
                        rs.getTimestamp("last_published_at"), null, 0));
            }
        }

        // 最后改动人：时间最新那条的 updated_by
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT v.ontology_id, v.updated_by
                     FROM cairn_ontology_version v
                     JOIN (SELECT ontology_id, MAX(updated_at) AS t
                           FROM cairn_ontology_version GROUP BY ontology_id) m
                       ON m.ontology_id = v.ontology_id AND m.t = v.updated_at
                     """)) {
            while (rs.next()) {
                long id = rs.getLong(1);
                var prev = out.get(id);
                if (prev != null) {
                    out.put(id, new OntologyStats(prev.versionCount(), prev.draftCount(),
                            prev.lastPublishedAt(), rs.getString(2), prev.conceptCount()));
                }
            }
        }

        // 概念数：只解析已发布版本
        for (var e : new ArrayList<>(out.entrySet())) {
            var pub = published(e.getKey());
            if (pub.isEmpty()) {
                continue;
            }
            try {
                long n = toOntology(pub.get().doc()).concepts().size();
                var p0 = e.getValue();
                out.put(e.getKey(), new OntologyStats(p0.versionCount(), p0.draftCount(),
                        p0.lastPublishedAt(), p0.lastUpdatedBy(), n));
            } catch (RuntimeException ex) {
                // 解析不了就当 0 —— 列表页不该因为一份坏文档整页报错
            }
        }
        return out;
    }

    public Optional<OntologySummary> findByName(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, description FROM cairn_ontology "
                     + "WHERE name = ? AND deleted_at IS NULL")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new OntologySummary(rs.getLong(1), rs.getString(2),
                                rs.getString(3)))
                        : Optional.empty();
            }
        }
    }

    /**
     * **最近发布**的那个本体 —— 生效的那一个。
     *
     * <h2>为什么需要这个</h2>
     *
     * <p>多个本体可以各自有已发布版本，但查询编译只用一个 ({@code ConceptClosure})。
     * 选哪个必须是**确定且一致**的规则，否则用户会看到「已发布」
     * 却发现没生效。
     *
     * <p>之前用的是 {@code list()} 的第一个 —— 那按名字排序，与
     * 「谁最后发布」无关。而运行时发布一个本体后，代码直接把它设为生效。
     * 于是重启前后可能对不上：重启前是刚发布那个，重启后变成字母序第一个。
     *
     * <p>现在统一成「最近发布」。这条规则同时满足两件事：
     * 运行时发布后立刻生效的那个，恰好就是重启后会选中的那个。
     *
     * @return 没有任何已发布本体时为空
     */
    public Optional<OntologySummary> latestPublished() throws SQLException {
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT o.id, o.name, o.description
                     FROM cairn_ontology o
                     JOIN cairn_ontology_version v
                       ON v.ontology_id = o.id AND v.status = 'PUBLISHED'
                     WHERE o.deleted_at IS NULL
                     ORDER BY v.published_at DESC, o.name ASC
                     LIMIT 1
                     """)) {
            return rs.next()
                    ? Optional.of(new OntologySummary(rs.getLong(1), rs.getString(2),
                            rs.getString(3)))
                    : Optional.empty();
        }
    }

    public long create(String name, String description) throws SQLException {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            throw new IllegalArgumentException(
                    "本体名必须以字母开头，只含字母数字下划线短横，最长 64");
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO cairn_ontology (name, description) VALUES (?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, description);
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) {
                k.next();
                return k.getLong(1);
            }
        }
    }

    public List<OntologyVersion> versions(long ontologyId) throws SQLException {
        List<OntologyVersion> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, ontology_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_ontology_version WHERE ontology_id = ?
                ORDER BY version_no DESC
                """)) {
            ps.setLong(1, ontologyId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        }
        return out;
    }

    public Optional<OntologyVersion> published(long ontologyId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, ontology_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_ontology_version WHERE ontology_id = ? AND status = 'PUBLISHED'
                """)) {
            ps.setLong(1, ontologyId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    public Optional<OntologyVersion> versionById(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, ontology_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_ontology_version WHERE id = ?
                """)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    private static OntologyVersion read(ResultSet rs) throws SQLException {
        return new OntologyVersion(
                rs.getLong("id"), rs.getLong("ontology_id"), rs.getInt("version_no"),
                ModelVersion.Status.valueOf(rs.getString("status")),
                rs.getString("doc"), rs.getInt("rev"),
                rs.getString("created_by"), rs.getString("updated_by"));
    }

    public OntologyVersion createDraft(long ontologyId, String doc, String by)
            throws SQLException {
        validate(doc);

        int next;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(version_no), 0) + 1 FROM cairn_ontology_version "
                        + "WHERE ontology_id = ?")) {
            ps.setLong(1, ontologyId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                next = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_ontology_version
                  (ontology_id, version_no, status, doc, rev, created_by, updated_by)
                VALUES (?, ?, 'DRAFT', ?, 1, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, ontologyId);
            ps.setInt(2, next);
            ps.setString(3, doc);
            ps.setString(4, by);
            ps.setString(5, by);
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) {
                k.next();
                return versionById(k.getLong(1)).orElseThrow();
            }
        }
    }

    public OntologyVersion updateDraft(long versionId, String doc, int expectedRev, String by)
            throws SQLException {
        validate(doc);
        OntologyVersion cur = versionById(versionId)
                .orElseThrow(() -> new IllegalArgumentException("本体版本不存在：" + versionId));
        if (cur.status() != ModelVersion.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有草稿能改。这个版本是 " + cur.status() + " —— 已发布的版本不可变");
        }
        if (cur.rev() != expectedRev) {
            throw new ModelStore.ConflictException(versionId, expectedRev, cur.rev());
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_ontology_version SET doc = ?, rev = rev + 1, updated_by = ?
                WHERE id = ? AND rev = ?
                """)) {
            ps.setString(1, doc);
            ps.setString(2, by);
            ps.setLong(3, versionId);
            ps.setInt(4, expectedRev);
            if (ps.executeUpdate() == 0) {
                throw new ModelStore.ConflictException(versionId, expectedRev, -1);
            }
        }
        return versionById(versionId).orElseThrow();
    }

    /**
     * 废弃一个本体（软删除）。理由见 {@code ModelStore.delete}。
     *
     * <h2>与模型不同：正在生效的本体不能删</h2>
     *
     * <p>删一个模型，{@code /query} 会返回 {@code model_not_published} ——
     * 用户看到报错，会来问，那是可见的失败。
     *
     * <p>但删一个**正在生效**的本体，后果是概念闭包突然变成空：
     * 模型里声明了概念归属的字段，按父概念筛选会**静默不展开**，
     * 查询照跑，只是结果少了子类型。那正是这个项目一直在防的失败模式
     * （见 ADR-0018 / ADR-0019）。
     *
     * <p>所以：生效中的本体必须先发布另一个本体顶替它，才能删。
     *
     * @param activeOntologyId 当前生效的本体 id（由调用方传入 —— store 不知道
     *                         生效规则，那是 ADR-0020 的事）
     * @throws IllegalArgumentException 本体不存在，或它是当前生效的那个
     */
    public void delete(long ontologyId, Long activeOntologyId) throws SQLException {
        if (activeOntologyId != null && activeOntologyId == ontologyId) {
            throw new IllegalArgumentException(
                    "这个本体正在生效，不能删除 —— 删掉会让按概念筛选静默不展开子类型。"
                            + "请先发布另一个本体顶替它。");
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_ontology SET deleted_at = CURRENT_TIMESTAMP
                WHERE id = ? AND deleted_at IS NULL
                """)) {
            ps.setLong(1, ontologyId);
            if (ps.executeUpdate() == 0) {
                throw new IllegalArgumentException("本体不存在或已废弃：" + ontologyId);
            }
        }
    }

    public void publish(long versionId, String by) throws SQLException {
        OntologyVersion v = versionById(versionId)
                .orElseThrow(() -> new IllegalArgumentException("本体版本不存在：" + versionId));
        validate(v.doc());

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_ontology_version SET status = 'ARCHIVED'
                WHERE ontology_id = ? AND status = 'PUBLISHED'
                """)) {
            ps.setLong(1, v.ontologyId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_ontology_version
                SET status = 'PUBLISHED', published_by = ?, published_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """)) {
            ps.setString(1, by);
            ps.setLong(2, versionId);
            ps.executeUpdate();
        }
    }

    // ────────────────────────────────────────────────────────
    // 解析
    // ────────────────────────────────────────────────────────

    /**
     * 校验文档能否加载成本体。
     *
     * <p>存草稿时就校验 —— 与模型一致。存一个环进去，用户下次打开
     * 才发现它坏了，那时已经不知道是哪次改动导致的。
     *
     * @throws IllegalArgumentException 加载失败，消息里带原因
     */
    public static Ontology validate(String doc) {
        try (InputStream in = new ByteArrayInputStream(
                doc.getBytes(StandardCharsets.UTF_8))) {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper(
                    new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature
                            .FAIL_ON_UNKNOWN_PROPERTIES, false);
            OssieOntologyDocument parsed = mapper.readValue(in, OssieOntologyDocument.class);
            return Ontology.of(parsed);
        } catch (IOException e) {
            throw new IllegalArgumentException(readableParseError(e), e);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * 把 Jackson 的报错翻译成用户能看懂的话。
     *
     * <p>原始消息长这样：
     * <pre>
     * Cannot construct instance of `java.util.ArrayList` (although at least one
     * Creator exists): no String-argument constructor/factory method to ...
     * </pre>
     * 它说的是「{@code extends} 要写成数组」。用户看不出这一点 ——
     * 他照着文档写了 {@code extends: Dept}，得到一堆 Java 类名。
     *
     * <p>所以按已知的几种写错方式给出**具体的**修改建议；认不出的
     * 保留原始消息（宁可难看，也不要把原因藏起来）。
     */
    static String readableParseError(IOException e) {
        if (e instanceof com.fasterxml.jackson.databind.exc.MismatchedInputException mie) {
            String path = mie.getPath().stream()
                    .map(r -> r.getFieldName() != null
                            ? r.getFieldName() : "[" + r.getIndex() + "]")
                    .collect(java.util.stream.Collectors.joining("."));
            String target = mie.getTargetType() == null
                    ? "" : mie.getTargetType().getSimpleName();
            if ("ArrayList".equals(target) || "List".equals(target)) {
                return "本体格式错误：`" + path + "` 应该是数组，"
                        + "写成 `key: [值]` 或在该行下方用 `- 值` 逐行列出。";
            }
            return "本体格式错误：`" + path + "` 的类型不对，"
                    + "期望 " + (target.isBlank() ? "另一种类型" : target) + "。";
        }
        String raw = e.getMessage() == null ? "" : e.getMessage().split("\n")[0];
        return "本体无法解析：" + raw
                + "。检查缩进（YAML 用空格不用 Tab）与字段名。";
    }

    /** 从库里的文档建一个可用的本体。 */
    public static Ontology toOntology(String doc) {
        return validate(doc);
    }
}
