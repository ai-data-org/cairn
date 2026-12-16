package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.entity.CairnDataSource;
import com.liusongbo.cairn.web.mapper.CairnDataSourceMapper;
import com.liusongbo.cairn.web.secret.LocalMasterKeyCipher;
import com.liusongbo.cairn.web.secret.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 数据源注册表的 MyBatis-Plus 持久化（替代原 {@code DataSourceStore}）。
 *
 * <p>密码通过 {@link SecretCipher} 加密后写 {@code password_enc}，AAD 绑定行 id；
 * 对外返回的条目永远不含明文或密文，只给 {@code passwordSet}。
 * 连接池参数按数据源单独保存，空字段回落到 {@code cairn.pool.*} 默认值。
 */
public class CairnDataSourceRepository {

    private static final Logger log = LoggerFactory.getLogger(CairnDataSourceRepository.class);

    private final CairnDataSourceMapper mapper;
    private final DataSourceConfig.PoolSettings defaultPool;
    private final SecretCipher cipher;

    public CairnDataSourceRepository(CairnDataSourceMapper mapper,
                                     CairnProperties props,
                                     SecretCipher cipher) {
        this.mapper = mapper;
        this.defaultPool = props == null || props.pool() == null
                ? DataSourceConfig.PoolSettings.defaults()
                : props.pool().toSettings();
        this.cipher = cipher == null ? LocalMasterKeyCipher.Unavailable.INSTANCE : cipher;
    }

    /** 一个已注册的数据源（永远不含明文/密文）。 */
    public record Entry(
            long id,
            String name,
            String jdbcUrl,
            String username,
            String dialect,
            String description,
            int rev,
            String updatedBy,
            boolean passwordSet,
            String passwordKeyId,
            Instant passwordUpdatedAt,
            int poolMaxSize,
            int poolMinIdle,
            long poolConnectionTimeoutMs,
            long poolIdleTimeoutMs,
            long poolMaxLifetimeMs
    ) {
        public DataSourceConfig.PoolSettings poolSettings() {
            return new DataSourceConfig.PoolSettings(
                    poolMaxSize, poolMinIdle, poolConnectionTimeoutMs,
                    poolIdleTimeoutMs, poolMaxLifetimeMs);
        }
    }

    /** 创建/更新时提交的连接池参数。null 表示用默认值（创建）或保持原值（更新）。 */
    public record PoolInput(
            Integer maxSize,
            Integer minIdle,
            Long connectionTimeoutMs,
            Long idleTimeoutMs,
            Long maxLifetimeMs
    ) {
        public boolean allNull() {
            return maxSize == null && minIdle == null && connectionTimeoutMs == null
                    && idleTimeoutMs == null && maxLifetimeMs == null;
        }
    }

    /** 连接测试的结果。 */
    public record TestResult(boolean ok, long elapsedMs, String product, String message) {
    }

    public List<Entry> list() {
        return mapper.selectList(new LambdaQueryWrapper<CairnDataSource>()
                        .isNull(CairnDataSource::getDeletedAt)
                        .orderByAsc(CairnDataSource::getName))
                .stream().map(this::map).toList();
    }

    public Entry byName(String name) {
        CairnDataSource row = mapper.selectOne(new LambdaQueryWrapper<CairnDataSource>()
                .eq(CairnDataSource::getName, name)
                .isNull(CairnDataSource::getDeletedAt));
        return row == null ? null : map(row);
    }

    /**
     * 新增。名字重复时抛 {@link IllegalArgumentException}。
     *
     * @param password 明文密码，可为空（无密码数据源）
     */
    @Transactional
    public long create(String name, String jdbcUrl, String username, String dialect,
                       String description, String password, PoolInput pool, String by) {
        validateName(name);
        if (byName(name) != null) {
            throw new IllegalArgumentException("数据源「" + name + "」已存在");
        }
        var settings = resolvePool(defaultPool, pool);
        boolean hasPassword = password != null && !password.isBlank();
        if (hasPassword && !cipher.available()) {
            // 在写库前就失败 —— 否则会留下一个「看起来登记了但密码没存」的行
            throw new IllegalStateException(cipherUnavailableMessage());
        }
        CairnDataSource softDeleted = mapper.selectOne(new LambdaQueryWrapper<CairnDataSource>()
                .eq(CairnDataSource::getName, name)
                .isNotNull(CairnDataSource::getDeletedAt));
        Instant now = Instant.now();
        long id;
        if (softDeleted != null) {
            id = softDeleted.getId();
            int nextRev = (softDeleted.getRev() == null ? 0 : softDeleted.getRev()) + 1;
            mapper.update(null, new LambdaUpdateWrapper<CairnDataSource>()
                    .eq(CairnDataSource::getId, id)
                    .set(CairnDataSource::getJdbcUrl, jdbcUrl)
                    .set(CairnDataSource::getUsername, username)
                    .set(CairnDataSource::getDialect, dialect)
                    .set(CairnDataSource::getDescription, description)
                    .set(CairnDataSource::getPasswordEnc, null)
                    .set(CairnDataSource::getPasswordAlg, null)
                    .set(CairnDataSource::getPasswordKeyId, null)
                    .set(CairnDataSource::getPasswordUpdatedAt, null)
                    .set(CairnDataSource::getPoolMaxSize, settings.maxPoolSize())
                    .set(CairnDataSource::getPoolMinIdle, settings.minIdle())
                    .set(CairnDataSource::getPoolConnectionTimeoutMs, settings.connectionTimeoutMs())
                    .set(CairnDataSource::getPoolIdleTimeoutMs, settings.idleTimeoutMs())
                    .set(CairnDataSource::getPoolMaxLifetimeMs, settings.maxLifetimeMs())
                    .set(CairnDataSource::getRev, nextRev)
                    .set(CairnDataSource::getUpdatedBy, by)
                    .set(CairnDataSource::getUpdatedAt, now)
                    .set(CairnDataSource::getDeletedAt, null));
        } else {
            CairnDataSource row = new CairnDataSource();
            row.setName(name);
            row.setJdbcUrl(jdbcUrl);
            row.setUsername(username);
            row.setDialect(dialect);
            row.setDescription(description);
            row.setPoolMaxSize(settings.maxPoolSize());
            row.setPoolMinIdle(settings.minIdle());
            row.setPoolConnectionTimeoutMs(settings.connectionTimeoutMs());
            row.setPoolIdleTimeoutMs(settings.idleTimeoutMs());
            row.setPoolMaxLifetimeMs(settings.maxLifetimeMs());
            row.setRev(1);
            row.setUpdatedBy(by);
            row.setUpdatedAt(now);
            mapper.insert(row);
            id = row.getId();
        }
        if (hasPassword) {
            writePassword(id, password, now);
        }
        return id;
    }

    /**
     * 改。乐观锁。
     *
     * @param password null=保持原密码；空串=清除密码；非空=设置新密码
     * @param pool     池参数；null 或全空=保持原值
     */
    @Transactional
    public int update(long id, String name, String jdbcUrl, String username,
                      String dialect, String description, String password,
                      PoolInput pool, int expectedRev, String by) {
        validateName(name);
        boolean setPassword = password != null && !password.isBlank();
        if (setPassword && !cipher.available()) {
            throw new IllegalStateException(cipherUnavailableMessage());
        }
        CairnDataSource current = mapper.selectOne(new LambdaQueryWrapper<CairnDataSource>()
                .eq(CairnDataSource::getId, id)
                .isNull(CairnDataSource::getDeletedAt));
        if (current == null) {
            throw OptimisticLockConflictException.version(id, expectedRev, -1);
        }
        Entry cur = map(current);
        if (cur.rev() != expectedRev) {
            throw OptimisticLockConflictException.version(id, expectedRev, cur.rev());
        }
        var settings = resolvePool(cur.poolSettings(), pool);
        if (name != null && !name.equals(cur.name())) {
            CairnDataSource sameName = mapper.selectOne(new LambdaQueryWrapper<CairnDataSource>()
                    .eq(CairnDataSource::getName, name)
                    .isNull(CairnDataSource::getDeletedAt));
            if (sameName != null && sameName.getId() != id) {
                throw new IllegalArgumentException("数据源「" + name + "」已存在");
            }
        }
        int next = expectedRev + 1;
        Instant now = Instant.now();
        int n = mapper.update(null, new LambdaUpdateWrapper<CairnDataSource>()
                .eq(CairnDataSource::getId, id)
                .eq(CairnDataSource::getRev, expectedRev)
                .isNull(CairnDataSource::getDeletedAt)
                .set(CairnDataSource::getName, name)
                .set(CairnDataSource::getJdbcUrl, jdbcUrl)
                .set(CairnDataSource::getUsername, username)
                .set(CairnDataSource::getDialect, dialect)
                .set(CairnDataSource::getDescription, description)
                .set(CairnDataSource::getPoolMaxSize, settings.maxPoolSize())
                .set(CairnDataSource::getPoolMinIdle, settings.minIdle())
                .set(CairnDataSource::getPoolConnectionTimeoutMs, settings.connectionTimeoutMs())
                .set(CairnDataSource::getPoolIdleTimeoutMs, settings.idleTimeoutMs())
                .set(CairnDataSource::getPoolMaxLifetimeMs, settings.maxLifetimeMs())
                .set(CairnDataSource::getRev, next)
                .set(CairnDataSource::getUpdatedBy, by)
                .set(CairnDataSource::getUpdatedAt, now));
        if (n == 0) {
            throw OptimisticLockConflictException.version(id, expectedRev, cur.rev());
        }
        if (password != null) {
            if (password.isBlank()) {
                clearPassword(id);
            } else {
                writePassword(id, password, now);
            }
        }
        return next;
    }

    /** 软删除。 */
    public void delete(String name) {
        mapper.update(null, new LambdaUpdateWrapper<CairnDataSource>()
                .eq(CairnDataSource::getName, name)
                .isNull(CairnDataSource::getDeletedAt)
                .set(CairnDataSource::getDeletedAt, Instant.now()));
    }

    /**
     * 试连。不经过连接池 —— 池会掩盖失败；超时设得很短。
     * 这是对外部业务库的连通性检查，用 JDBC 直连目标库。
     */
    public TestResult test(Entry e) {
        long start = System.nanoTime();
        if (!e.passwordSet()) {
            return new TestResult(false, 0, null,
                    "该数据源没有保存密码，请先在配置台设置密码。");
        }
        String pass;
        try {
            pass = decryptPassword(e);
        } catch (RuntimeException ex) {
            return new TestResult(false, 0, null, ex.getMessage());
        }
        Properties props = new Properties();
        props.setProperty("user", e.username() == null ? "" : e.username());
        props.setProperty("password", pass == null ? "" : pass);
        props.setProperty("connectTimeout", "5000");
        props.setProperty("loginTimeout", "5");
        try (Connection c = DriverManager.getConnection(e.jdbcUrl(), props)) {
            String product = c.getMetaData().getDatabaseProductName()
                    + " " + c.getMetaData().getDatabaseProductVersion();
            long ms = (System.nanoTime() - start) / 1_000_000;
            return new TestResult(true, ms, product, "连接成功");
        } catch (SQLException ex) {
            long ms = (System.nanoTime() - start) / 1_000_000;
            return new TestResult(false, ms, null, ex.getMessage());
        }
    }

    /** 解密该数据源的密码。没有存密码时返回 null。 */
    public String decryptPassword(Entry e) {
        if (!e.passwordSet()) {
            return null;
        }
        CairnDataSource row;
        try {
            row = mapper.selectById(e.id());
        } catch (RuntimeException ex) {
            throw new IllegalStateException(
                    "读取数据源「" + e.name() + "」的密码失败：" + ex.getMessage(), ex);
        }
        String enc = row == null ? null : row.getPasswordEnc();
        if (enc == null || enc.isBlank()) {
            return null;
        }
        try {
            return cipher.decrypt(enc, aad(e.id()));
        } catch (RuntimeException ex) {
            throw new IllegalStateException(
                    "数据源「" + e.name() + "」的密码无法解密：" + ex.getMessage(), ex);
        }
    }

    /**
     * 把注册表里的数据源变成可执行的 {@link DataSourceConfig} 列表。
     * 没有密码或解密失败的数据源跳过并记日志，不让整个服务起不来。
     */
    public List<DataSourceConfig> toConfigs() {
        List<DataSourceConfig> out = new ArrayList<>();
        for (Entry e : list()) {
            String pass;
            try {
                pass = decryptPassword(e);
            } catch (RuntimeException ex) {
                log.warn("数据源「{}」的密码无法解密，已跳过：{}", e.name(), ex.getMessage());
                continue;
            }
            if (pass == null) {
                log.warn("数据源「{}」没有保存密码，已跳过。引用它的模型会查询失败。", e.name());
                continue;
            }
            SqlDialect dialect;
            try {
                dialect = SqlDialect.of(e.dialect());
            } catch (IllegalArgumentException ex) {
                log.warn("数据源「{}」的方言「{}」不认识，已跳过：{}",
                        e.name(), e.dialect(), ex.getMessage());
                continue;
            }
            out.add(new DataSourceConfig(
                    e.name(), dialect, e.jdbcUrl(), e.username(), pass, e.poolSettings()));
        }
        return out;
    }

    // ── 内部 ──

    private void writePassword(long id, String plaintext, Instant now) {
        String enc = cipher.encrypt(plaintext, aad(id));
        mapper.update(null, new LambdaUpdateWrapper<CairnDataSource>()
                .eq(CairnDataSource::getId, id)
                .set(CairnDataSource::getPasswordEnc, enc)
                .set(CairnDataSource::getPasswordAlg, cipher.algorithm())
                .set(CairnDataSource::getPasswordKeyId, cipher.keyId())
                .set(CairnDataSource::getPasswordUpdatedAt, now)
                .set(CairnDataSource::getUpdatedAt, now));
    }

    private void clearPassword(long id) {
        mapper.update(null, new LambdaUpdateWrapper<CairnDataSource>()
                .eq(CairnDataSource::getId, id)
                .set(CairnDataSource::getPasswordEnc, null)
                .set(CairnDataSource::getPasswordAlg, null)
                .set(CairnDataSource::getPasswordKeyId, null)
                .set(CairnDataSource::getPasswordUpdatedAt, null)
                .set(CairnDataSource::getUpdatedAt, Instant.now()));
    }

    private static String aad(long id) {
        return "datasource:" + id;
    }

    private String cipherUnavailableMessage() {
        return "未配置主密钥（CAIRN_MASTER_KEY 或 CAIRN_MASTER_KEY_FILE），无法保存数据源密码。";
    }

    /** 把提交的池参数解析成完整设置；null 字段保持 base 原值。 */
    public static DataSourceConfig.PoolSettings resolvePool(
            DataSourceConfig.PoolSettings base, PoolInput in) {
        if (in == null) {
            return base;
        }
        return new DataSourceConfig.PoolSettings(
                in.maxSize() == null ? base.maxPoolSize() : in.maxSize(),
                in.minIdle() == null ? base.minIdle() : in.minIdle(),
                in.connectionTimeoutMs() == null
                        ? base.connectionTimeoutMs() : in.connectionTimeoutMs(),
                in.idleTimeoutMs() == null ? base.idleTimeoutMs() : in.idleTimeoutMs(),
                in.maxLifetimeMs() == null ? base.maxLifetimeMs() : in.maxLifetimeMs());
    }

    private static void validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("数据源名不能为空");
        }
        if (!name.matches("[A-Za-z][A-Za-z0-9_-]*")) {
            throw new IllegalArgumentException(
                    "数据源名只能以字母开头，包含字母、数字、下划线、短横：" + name);
        }
    }

    private Entry map(CairnDataSource row) {
        boolean passwordSet = row.getPasswordEnc() != null && !row.getPasswordEnc().isBlank();
        return new Entry(
                row.getId(),
                row.getName(),
                row.getJdbcUrl(),
                row.getUsername(),
                row.getDialect(),
                row.getDescription(),
                row.getRev() == null ? 0 : row.getRev(),
                row.getUpdatedBy(),
                passwordSet,
                row.getPasswordKeyId(),
                row.getPasswordUpdatedAt(),
                row.getPoolMaxSize() == null ? defaultPool.maxPoolSize() : row.getPoolMaxSize(),
                row.getPoolMinIdle() == null ? defaultPool.minIdle() : row.getPoolMinIdle(),
                row.getPoolConnectionTimeoutMs() == null
                        ? defaultPool.connectionTimeoutMs() : row.getPoolConnectionTimeoutMs(),
                row.getPoolIdleTimeoutMs() == null
                        ? defaultPool.idleTimeoutMs() : row.getPoolIdleTimeoutMs(),
                row.getPoolMaxLifetimeMs() == null
                        ? defaultPool.maxLifetimeMs() : row.getPoolMaxLifetimeMs());
    }
}
