package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.auth.PolicyLoader;
import com.liusongbo.cairn.spec.auth.RuleBasedPolicy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;

/**
 * 权限策略的存储。单行表 {@code cairn_access_policy}。
 *
 * <h2>为什么保存时**立刻解析**</h2>
 *
 * <p>存进去一份解析不了的策略，等于让下一次查询启动时炸掉 ——
 * 而那时运维已经走了，看到的是「服务起不来」。
 *
 * <p>所以保存路径上先解析一遍：格式错就当场拒绝，带规则名与字段名。
 * 存进去的一定是能用的。
 *
 * <h2>读取失败时的行为</h2>
 *
 * <p>库里存着一份坏策略（比如有人直接改库）时，{@link #load()} 抛异常。
 * 调用方应当据此**回退到全拒** —— 不是回退到上次成功的那份。
 * 理由与 ADR-0007 一致：回退到旧策略意味着「用一份没人确认过的规则放行」，
 * 而全拒是可见的、可修的。
 */
public final class AccessPolicyStore {

    private final Connection conn;

    public AccessPolicyStore(Connection conn) {
        this.conn = conn;
    }

    /** 库里有没有策略。没有 = 从未配置过。 */
    public boolean exists() throws SQLException {
        try (Statement0 s = new Statement0(conn)) {
            return s.exists();
        }
    }

    /**
     * 当前策略文档。空表示从未配置过。
     */
    public record Doc(String doc, int rev, String updatedBy, Instant updatedAt) {
        public boolean isEmpty() {
            return doc == null || doc.isBlank();
        }
    }

    public Doc current() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT doc, rev, updated_by, updated_at FROM cairn_access_policy WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                return new Doc("", 0, null, null);
            }
            var ts = rs.getTimestamp(4);
            return new Doc(rs.getString(1), rs.getInt(2), rs.getString(3),
                    ts == null ? null : ts.toInstant());
        }
    }

    /**
     * 加载并解析成策略。
     *
     * @return 解析好的策略。从未配置时返回 {@link RuleBasedPolicy#empty()}（全拒）
     * @throws PolicyLoader.PolicyFormatException 库里的策略解析不了
     */
    public RuleBasedPolicy load() throws SQLException {
        Doc d = current();
        if (d.isEmpty()) {
            return RuleBasedPolicy.empty();
        }
        return PolicyLoader.load(d.doc(), "cairn_access_policy");
    }

    /**
     * 保存策略。**先解析再写** —— 存进去的一定能用。
     *
     * @param expectedRev 客户端读到的 rev。不匹配抛 {@link ConflictException}
     * @return 新的 rev
     */
    public int save(String doc, int expectedRev, String by)
            throws SQLException, PolicyLoader.PolicyFormatException {
        // 解析失败会在这一行抛出，带规则名 —— 不会写进库
        RuleBasedPolicy parsed = PolicyLoader.load(doc, "提交的策略");

        Doc cur = current();
        if (cur.rev() != expectedRev) {
            throw new ConflictException(expectedRev, cur.rev());
        }
        int next = expectedRev + 1;
        if (cur.isEmpty() && expectedRev == 0) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO cairn_access_policy (id, doc, rev, updated_by) "
                            + "VALUES (1, ?, ?, ?)")) {
                ps.setString(1, doc);
                ps.setInt(2, next);
                ps.setString(3, by);
                ps.executeUpdate();
            }
        } else {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE cairn_access_policy SET doc = ?, rev = ?, updated_by = ? "
                            + "WHERE id = 1 AND rev = ?")) {
                ps.setString(1, doc);
                ps.setInt(2, next);
                ps.setString(3, by);
                ps.setInt(4, expectedRev);
                int n = ps.executeUpdate();
                if (n == 0) {
                    // 并发保存：另一个请求先写成功了
                    throw new ConflictException(expectedRev, current().rev());
                }
            }
        }
        // 解析结果不返回 —— 调用方要的是「存好了」，而能存好就说明能解析。
        // 让它再解析一次只是浪费，且返回值语义模糊（是刚存的还是当前的？）
        assert parsed != null;
        return next;
    }

    /** 乐观锁冲突。 */
    public static final class ConflictException extends RuntimeException {
        private final int expected;
        private final int actual;

        public ConflictException(int expected, int actual) {
            super("策略已被他人修改（期望 rev=" + expected + "，实际 rev=" + actual + "）");
            this.expected = expected;
            this.actual = actual;
        }

        public int expected() {
            return expected;
        }

        public int actual() {
            return actual;
        }
    }

    /** 小工具：避免在 exists() 里重复 try-with-resources 的样板。 */
    private static final class Statement0 implements AutoCloseable {
        private final PreparedStatement ps;
        private final ResultSet rs;

        Statement0(Connection conn) throws SQLException {
            this.ps = conn.prepareStatement(
                    "SELECT 1 FROM cairn_access_policy WHERE id = 1");
            this.rs = ps.executeQuery();
        }

        boolean exists() throws SQLException {
            return rs.next();
        }

        @Override
        public void close() throws SQLException {
            rs.close();
            ps.close();
        }
    }
}
