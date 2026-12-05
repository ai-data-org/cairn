package com.cairn.runtime.config;

import com.cairn.spec.model.SemanticModel;
import com.cairn.spec.ossie.OssieLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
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
        ensureDefaultModel();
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
                     "SELECT id, name, description FROM cairn_model ORDER BY name")) {
            while (rs.next()) {
                out.add(new ModelSummary(rs.getLong(1), rs.getString(2), rs.getString(3)));
            }
        }
        return out;
    }

    public Optional<ModelSummary> findModelByName(String name) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, name, description FROM cairn_model WHERE name = ?")) {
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
