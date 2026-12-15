package com.liusongbo.cairn.web.config;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 协作评论：**追加式，没有编辑，没有删除**。
 *
 * <h2>为什么不能改</h2>
 *
 * <p>评论的价值在于「当时谁说了什么」。一旦可编辑，它变成「现在是这么说的」——
 * 而那件事模型里的说明字段已经做了，而且做得更合适（它会跟着版本走、
 * 会参与编译）。一条能被悄悄改掉的评论，不值得信任它记录的任何历史。
 *
 * <p>这也是为什么评论**不进模型文档**：文档会被新版本覆盖，评论不会。
 *
 * <h2>为什么主体是一个自由字符串</h2>
 *
 * <p>评论可以挂在模型、指标、版本上。为每种主体建一张表，会得到三份
 * 几乎一样的查询代码和三个几乎一样的界面。这里用 {@code subject} 一个
 * 字符串，格式约定在 {@link Subject} 里，由前端统一渲染。
 *
 * <p>代价是：主体拼错了不会有数据库层面的报错。所以 {@link Subject} 提供
 * 解析与校验，写入口径只有一处。
 */
public final class CommentStore {

    /** 正文长度上限。够写清一段理由，又不至于变成一篇文档。 */
    private static final int MAX_BODY = 4000;
    private static final int MAX_AUTHOR = 128;

    private final Connection conn;

    public CommentStore(Connection conn) {
        this.conn = conn;
    }

    /**
     * 评论对象。
     *
     * <p>三种前缀：
     * <ul>
     *   <li>{@code model:<name>} —— 整个模型</li>
     *   <li>{@code metric:<model>.<metric>} —— 某个指标</li>
     *   <li>{@code version:<id>} —— 某个版本</li>
     * </ul>
     */
    public record Subject(Type type, String model, String metric, Long versionId) {

        public enum Type { MODEL, METRIC, VERSION }

        /**
         * 解析 {@code subject} 串。
         *
         * <p><b>严格校验而不是尽力而为。</b> 一个拼错的主体串如果被接受，
         * 这条评论会挂在一个不存在的地方 —— 写的人以为写上了，看的人找不到。
         */
        public static Subject parse(String raw) {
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
                    // 按**第一个**点切，不按最后一个。模型名是标识符，不含点；
                    // 按最后一个切会把 retail.booked_revenue.v2 拆成
                    // 模型 "retail.booked_revenue" —— 那是一个不存在的模型，
                    // 于是这条评论挂到无主之地，谁也找不到。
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

        /** 标准写法。**写库时必须用它**，不要让调用方自己拼。 */
        public String serialize() {
            return switch (type) {
                case MODEL -> "model:" + model;
                case METRIC -> "metric:" + model + "." + metric;
                case VERSION -> "version:" + versionId;
            };
        }
    }

    /**
     * 一条评论。
     *
     * @param body 纯文本。**不解析 markdown** —— 这里的读者是同事，
     *             不是渲染器；解析会引入一套格式化语法，而那需要文档
     */
    public record Comment(long id, String subject, String body, String author, Instant at) {
    }

    /** 追加一条。返回落库后的记录（带 id 与时间）。 */
    public Comment add(String rawSubject, String body, String author) throws SQLException {
        Subject subject = Subject.parse(rawSubject);
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("评论内容不能为空");
        }
        if (body.length() > MAX_BODY) {
            throw new IllegalArgumentException(
                    "评论太长（" + body.length() + " 字，上限 " + MAX_BODY + "）。"
                            + "长文请写进模型说明或目标文档。");
        }
        String who = author == null || author.isBlank() ? "anonymous" : author.trim();
        if (who.length() > MAX_AUTHOR) {
            throw new IllegalArgumentException("作者名太长");
        }

        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO cairn_comment (subject, body, author) VALUES (?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, subject.serialize());
            ps.setString(2, body);
            ps.setString(3, who);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                long id = keys.getLong(1);
                return find(id).orElseThrow();
            }
        }
    }

    /** 某个主体下的评论，按时间正序（最早的在上面，像对话）。 */
    public List<Comment> list(String rawSubject) throws SQLException {
        Subject subject = Subject.parse(rawSubject);
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, subject, body, author, created_at
                FROM cairn_comment WHERE subject = ? ORDER BY created_at, id
                """)) {
            ps.setString(1, subject.serialize());
            try (ResultSet rs = ps.executeQuery()) {
                List<Comment> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(read(rs));
                }
                return out;
            }
        }
    }

    /**
     * 某个模型下的全部评论 —— 含模型本身、它的指标、它的版本。
     *
     * <p>用 {@code LIKE 'model:name.%'} 前缀匹配。指标名里可能有 {@code .}
     * （模型名本身不会），所以用 {@code model:} 与 {@code metric:model.} 两种前缀，
     * 而不是一个前缀扫全部。
     */
    public List<Comment> forModel(String modelName) throws SQLException {
        String modelSubject = "model:" + modelName;
        String metricPrefix = "metric:" + modelName + ".";
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, subject, body, author, created_at
                FROM cairn_comment
                WHERE subject = ? OR subject LIKE ?
                ORDER BY created_at, id
                """)) {
            ps.setString(1, modelSubject);
            // LIKE 的通配符：metric 名的前缀。模型名与指标名都可能含 `_`
            // （MySQL 的 LIKE 把 `_` 当单字符通配），所以要转义。
            ps.setString(2, escapeLike(metricPrefix) + "%");
            try (ResultSet rs = ps.executeQuery()) {
                List<Comment> out = new ArrayList<>();
                while (rs.next()) {
                    out.add(read(rs));
                }
                return out;
            }
        }
    }

    /**
     * 每个主体的最新一条评论时间。列表页用它显示「最近讨论」。
     */
    public java.util.Map<String, Instant> lastBySubject() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT subject, MAX(created_at) AS last_at
                FROM cairn_comment GROUP BY subject
                """);
             ResultSet rs = ps.executeQuery()) {
            java.util.Map<String, Instant> out = new java.util.LinkedHashMap<>();
            while (rs.next()) {
                Timestamp t = rs.getTimestamp("last_at");
                out.put(rs.getString("subject"), t == null ? null : t.toInstant());
            }
            return out;
        }
    }

    private Optional<Comment> find(long id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, subject, body, author, created_at FROM cairn_comment WHERE id = ?
                """)) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    private static Comment read(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("created_at");
        return new Comment(
                rs.getLong("id"),
                rs.getString("subject"),
                rs.getString("body"),
                rs.getString("author"),
                at == null ? Instant.now() : at.toInstant());
    }

    /** 转义 LIKE 里的通配符。MySQL 与 H2 都用反斜杠。 */
    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
