package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;

import java.io.IOException;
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
 * 模型配置的存储。见 ADR-0010。
 *
 * <h2>乐观锁的工作方式</h2>
 *
 * <p>每个版本有一个 {@code rev}。保存草稿时调用方提交它读到的那个 rev，
 * 不匹配说明有人先改了 —— 抛 {@link ConflictException}，由上层提示用户。
 *
 * <p>不用悲观锁：编辑是长事务（人在思考），锁住会让人干等半小时。
 * 而冲突本身并不常见。
 *
 * <h2>发布是破坏性操作</h2>
 *
 * <p>发布一个错误模型会让所有后续查询受影响，所以：
 * <ul>
 *   <li>发布前跑校验（{@link #validate}）</li>
 *   <li>同一个模型同时只有一个 PUBLISHED</li>
 *   <li>旧的 PUBLISHED 转 ARCHIVED，不删除 —— 追溯时要能找回</li>
 *   <li>落一条 {@code cairn_model_release} 记录</li>
 * </ul>
 */
public final class ModelStore {

    private final Connection conn;

    public ModelStore(Connection conn) {
        this.conn = conn;
    }

    /**
     * 底层连接。
     *
     * <p>给 {@link OntologyStore} 用 —— 本体与模型同库（ADR-0014），
     * 共用一个连接比再传一份配置简单。
     */
    public Connection connection() {
        return conn;
    }

    /** 建表。幂等。 */
    public void ensureSchema() throws SQLException, IOException {
        String ddl;
        try (var in = ModelStore.class.getResourceAsStream("/cairn-schema.sql")) {
            if (in == null) {
                throw new IOException("找不到 /cairn-schema.sql");
            }
            ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // 按分号切，去掉注释行
        for (String stmt : ddl.split(";")) {
            String s = stripComments(stmt).trim();
            if (!s.isEmpty()) {
                try (Statement st = conn.createStatement()) {
                    st.execute(s);
                }
            }
        }
        // 已有库的补列。
        //
        // CREATE TABLE IF NOT EXISTS 对**已存在**的表什么都不做 —— 加了新列
        // 之后老库不会自动有它。这里的 ALTER 必须幂等：查 information_schema
        // 再决定要不要加，而不是靠捕获异常（那会把真实错误也吞掉）。
        addColumnIfMissing(conn, "cairn_model", "deleted_at",
                "TIMESTAMP NULL COMMENT '废弃时间。非空表示已删除'");
        addColumnIfMissing(conn, "cairn_ontology", "deleted_at",
                "TIMESTAMP NULL COMMENT '废弃时间。非空表示已删除'");

        ensureDefaultModel();
    }

    /**
     * 幂等补列。
     *
     * <p>用 {@code information_schema} 判断而不是「试一下，失败就忽略」——
     * 后者会把锁超时、权限不足也当成「列已存在」，于是迁移静默失败。
     */
    static void addColumnIfMissing(java.sql.Connection conn, String table,
                                   String column, String definition) throws SQLException {
        // 用 ResultSetMetaData 而不是 information_schema：
        // 后者在 MySQL 与 H2 的 schema 名称、大小写处理上不一致
        // （H2 报 Duplicate column name，说明上面的判断根本没命中）。
        // 元数据接口是 JDBC 标准，两边行为一致。
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + table + " WHERE 1 = 0")) {
            var meta = rs.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                if (column.equalsIgnoreCase(meta.getColumnName(i))) {
                    return;
                }
            }
        }
        try (Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        }
    }

    private static String stripComments(String sql) {
        StringBuilder sb = new StringBuilder();
        for (String line : sql.split("\n")) {
            String t = line.trim();
            if (!t.startsWith("--")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private void ensureDefaultModel() throws SQLException {
        if (findModelByName("default").isPresent()) {
            return;
        }
        long id = createModel("default", "默认模型");
        // 给一个空的可发布起点 —— 否则用户第一件事是「新建模型」，
        // 而那一步没有内容可填，体验很差
        createDraft(id, """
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

    // ────────────────────────────────────────────────────────
    // 模型
    // ────────────────────────────────────────────────────────

    public record ModelSummary(long id, String name, String description) {
    }

    public List<ModelSummary> listModels() throws SQLException {
        List<ModelSummary> out = new ArrayList<>();
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery(
                     "SELECT id, name, description FROM cairn_model "
                     + "WHERE deleted_at IS NULL ORDER BY name")) {
            while (rs.next()) {
                out.add(new ModelSummary(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        return out;
    }

    /**
     * 一个模型的统计。
     *
     * @param versionCount   总版本数（含草稿、已归档）
     * @param draftCount     草稿数。**大于 0 表示有没发布过的改动**
     * @param lastPublishedAt 最后一次发布时间。null = 从未发布
     * @param lastUpdatedBy  最后一次改动的人
     */
    public record ModelStats(long versionCount, long draftCount,
                             java.sql.Timestamp lastPublishedAt,
                             String lastUpdatedBy) {
        public static ModelStats empty() {
            return new ModelStats(0, 0, null, null);
        }
    }

    /**
     * 批量取统计。**一次查询、一条 SQL** ——
     * 列表页要 N 个模型，逐个查就是 N+1。
     *
     * <p>**每个模型都有条目，哪怕没有版本**（值为全零的 {@link ModelStats}）。
     * 早先只放有版本的模型，调用方 `get()` 拿到 null，列表页渲染成
     * `undefined` / `NaN` —— 「0 个版本」是一个真实状态，不该缺席。
     */
    public Map<Long, ModelStats> statsByModelId() throws SQLException {
        Map<Long, ModelStats> out = new HashMap<>();
        // 先给所有模型填零值，再被下面的聚合覆盖
        for (var m : listModels()) {
            out.put(m.id(), ModelStats.empty());
        }
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT model_id,
                            COUNT(*) AS version_count,
                            SUM(CASE WHEN status = 'DRAFT' THEN 1 ELSE 0 END) AS draft_count,
                            MAX(published_at) AS last_published_at,
                            MAX(created_at) AS last_created_at
                     FROM cairn_model_version
                     GROUP BY model_id
                     """)) {
            while (rs.next()) {
                out.put(rs.getLong("model_id"), new ModelStats(
                        rs.getLong("version_count"),
                        rs.getLong("draft_count"),
                        rs.getTimestamp("last_published_at"),
                        null));
            }
        }
        /*
         * 最后改动人单独取。它不在版本聚合里 —— 要的是「时间最新那一条的
         * updated_by」，不是 MAX(updated_by)（那是字典序最大的人名）。
         */
        try (Statement s = conn.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT v.model_id, v.updated_by
                     FROM cairn_model_version v
                     JOIN (SELECT model_id, MAX(updated_at) AS t
                           FROM cairn_model_version GROUP BY model_id) m
                       ON m.model_id = v.model_id AND m.t = v.updated_at
                     """)) {
            while (rs.next()) {
                long id = rs.getLong(1);
                var prev = out.get(id);
                if (prev != null) {
                    out.put(id, new ModelStats(prev.versionCount(), prev.draftCount(),
                            prev.lastPublishedAt(), rs.getString(2)));
                }
            }
        }
        return out;
    }

    public Optional<ModelSummary> findModelByName(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, description FROM cairn_model "
                     + "WHERE name = ? AND deleted_at IS NULL")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new ModelSummary(rs.getLong(1), rs.getString(2),
                                rs.getString(3)))
                        : Optional.empty();
            }
        }
    }

    public long createModel(String name, String description) throws SQLException {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9_-]{0,63}")) {
            // 模型名会出现在 URL 里，限死 ASCII 与长度
            throw new IllegalArgumentException(
                    "模型名必须以字母开头，只含字母数字下划线短横，最长 64");
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO cairn_model (name, description) VALUES (?, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, description);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return keys.getLong(1);
            }
        }
    }

    // ────────────────────────────────────────────────────────
    // 版本
    // ────────────────────────────────────────────────────────

    /** 一个模型的全部版本，新到旧。 */
    public List<ModelVersion> listVersions(long modelId) throws SQLException {
        List<ModelVersion> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, model_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_model_version
                WHERE model_id = ?
                ORDER BY version_no DESC
                """)) {
            ps.setLong(1, modelId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(read(rs));
                }
            }
        }
        return out;
    }

    /** 当前生效的版本。没有发布过时为空。 */
    public Optional<ModelVersion> published(long modelId) throws SQLException {
        return one("""
                SELECT id, model_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_model_version
                WHERE model_id = ? AND status = 'PUBLISHED'
                """, modelId);
    }

    public Optional<ModelVersion> byId(long versionId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, model_id, version_no, status, doc, rev, created_by, updated_by
                FROM cairn_model_version WHERE id = ?
                """)) {
            ps.setLong(1, versionId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    private Optional<ModelVersion> one(String sql, long modelId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, modelId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    private static ModelVersion read(ResultSet rs) throws SQLException {
        return new ModelVersion(
                rs.getLong("id"),
                rs.getLong("model_id"),
                rs.getInt("version_no"),
                ModelVersion.Status.valueOf(rs.getString("status")),
                rs.getString("doc"),
                rs.getInt("rev"),
                rs.getString("created_by"),
                rs.getString("updated_by"));
    }

    /** 新建草稿。版本号自动递增。 */
    public ModelVersion createDraft(long modelId, String doc, String by) throws SQLException {
        // 校验能加载 —— 存进去的东西必须能编译，否则发布时才炸
        validate(doc);

        int next;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(MAX(version_no), 0) + 1 FROM cairn_model_version WHERE model_id = ?")) {
            ps.setLong(1, modelId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                next = rs.getInt(1);
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_model_version
                  (model_id, version_no, status, doc, rev, created_by, updated_by)
                VALUES (?, ?, 'DRAFT', ?, 1, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setLong(1, modelId);
            ps.setInt(2, next);
            ps.setString(3, doc);
            ps.setString(4, by);
            ps.setString(5, by);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return byId(keys.getLong(1)).orElseThrow();
            }
        }
    }

    /**
     * 更新草稿内容。乐观锁：{@code expectedRev} 与库里的不一致就冲突。
     *
     * @throws ConflictException 有人先改了
     * @throws IllegalStateException 不是草稿（已发布的版本不能改 —— 见 ADR-0010）
     */
    public ModelVersion updateDraft(long versionId, String doc, int expectedRev, String by)
            throws SQLException {
        validate(doc);

        ModelVersion current = byId(versionId)
                .orElseThrow(() -> new IllegalArgumentException("版本不存在：" + versionId));
        if (current.status() != ModelVersion.Status.DRAFT) {
            throw new IllegalStateException(
                    "只有草稿能改。这个版本是 " + current.status()
                            + " —— 已发布的版本不可变（ADR-0010）");
        }
        if (current.rev() != expectedRev) {
            throw new ConflictException(versionId, expectedRev, current.rev());
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_model_version
                SET doc = ?, rev = rev + 1, updated_by = ?
                WHERE id = ? AND rev = ?
                """)) {
            ps.setString(1, doc);
            ps.setString(2, by);
            ps.setLong(3, versionId);
            ps.setInt(4, expectedRev);
            int n = ps.executeUpdate();
            if (n == 0) {
                // 上面查过 rev 相等，这里还失败说明有人在这两步之间改了 ——
                // 竞态窗口很小但不能假设没有
                throw new ConflictException(versionId, expectedRev, -1);
            }
        }
        return byId(versionId).orElseThrow();
    }

    /**
     * 发布：把版本切成 PUBLISHED，旧的 PUBLISHED 转 ARCHIVED。
     *
     * <p>发布前会重新校验模型 —— 因为草稿存进来之后可能被手工改过库，
     * 或者 Ossie 规范变了。
     */
    /**
     * 废弃一个模型（软删除）。
     *
     * <h2>为什么不硬删</h2>
     *
     * <p>{@code cairn_model_release} 存着「谁在什么时候发布了什么版本」——
     * 那是回溯事故的唯一证据，ADR-0011 的影响面分析也依赖发布历史。
     * 硬删会让「上周到底发布的是哪版、谁发的」永远查不到。
     *
     * <p>所以只标记 {@code deleted_at}：列表与查询不再返回它，
     * 历史记录原样留着。
     *
     * <h2>已发布的模型可以先废弃</h2>
     *
     * <p>与本体不同：模型被删除后，{@code /query} 会返回
     * {@code model_not_published}（没有已发布版本），那是**可见的报错**，
     * 用户会来问。而本体被删除会导致概念闭包静默变空 —— 见
     * {@code OntologyStore.delete} 的说明。
     *
     * @throws IllegalArgumentException 模型不存在
     */
    public void delete(long modelId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_model SET deleted_at = CURRENT_TIMESTAMP
                WHERE id = ? AND deleted_at IS NULL
                """)) {
            ps.setLong(1, modelId);
            int n = ps.executeUpdate();
            if (n == 0) {
                // 0 行 = 不存在或已经删过。两种情况都该明确告知，
                // 而不是静默成功（用户会以为删了别的东西）。
                throw new IllegalArgumentException(
                        "模型不存在或已废弃：" + modelId);
            }
        }
    }

    public void publish(long versionId, String by, String note) throws SQLException {
        ModelVersion v = byId(versionId)
                .orElseThrow(() -> new IllegalArgumentException("版本不存在：" + versionId));
        validate(v.doc());

        // 归档旧的
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_model_version SET status = 'ARCHIVED'
                WHERE model_id = ? AND status = 'PUBLISHED'
                """)) {
            ps.setLong(1, v.modelId());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE cairn_model_version
                SET status = 'PUBLISHED', published_by = ?, published_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """)) {
            ps.setString(1, by);
            ps.setLong(2, versionId);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_model_release (model_id, version_id, released_by, note)
                VALUES (?, ?, ?, ?)
                """)) {
            ps.setLong(1, v.modelId());
            ps.setLong(2, versionId);
            ps.setString(3, by);
            ps.setString(4, note);
            ps.executeUpdate();
        }
    }

    /**
     * 校验文档能否加载成模型。
     *
     * <p>存草稿时就校验 —— 存一个加载不了的东西进去，用户下次打开编辑器
     * 才发现它坏了，而那时已经不知道是哪个改动导致的。
     *
     * @throws IllegalArgumentException 加载失败，消息里带原因
     */
    public static SemanticModel validate(String doc) {
        try {
            return OssieLoader.load(
                    new java.io.ByteArrayInputStream(doc.getBytes(StandardCharsets.UTF_8)),
                    "<store>");
        } catch (OssieLoader.OssieLoadException e) {
            throw new IllegalArgumentException("模型无法加载：" + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalArgumentException("模型无法加载：" + e.getMessage(), e);
        }
    }

    /** 乐观锁冲突。 */
    public static final class ConflictException extends RuntimeException {
        private final long versionId;
        private final int expected;
        private final int actual;

        public ConflictException(long versionId, int expected, int actual) {
            super("版本已被他人修改（期望 rev=" + expected + "，实际 rev=" + actual
                    + "）。请刷新后重试。");
            this.versionId = versionId;
            this.expected = expected;
            this.actual = actual;
        }

        public long versionId() {
            return versionId;
        }

        public int expected() {
            return expected;
        }

        public int actual() {
            return actual;
        }
    }
}
