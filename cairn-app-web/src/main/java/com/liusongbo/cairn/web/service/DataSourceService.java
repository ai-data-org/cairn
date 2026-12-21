package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.dto.DataSourceCreateRequest;
import com.liusongbo.cairn.web.dto.DataSourceUpdateRequest;
import com.liusongbo.cairn.web.entity.CairnDataSource;
import com.liusongbo.cairn.web.http.OptimisticLockConflictException;
import com.liusongbo.cairn.web.http.RequestValidationException;
import com.liusongbo.cairn.web.mapper.CairnDataSourceMapper;
import com.liusongbo.cairn.web.util.AdminSupport;
import com.liusongbo.cairn.web.util.LocalMasterKeyCipher;
import com.liusongbo.cairn.web.util.SecretCipher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 数据源注册表：注册、更新、软删除、连接测试与连接池参数解析。
 *
 * <p>密码通过 {@link SecretCipher} 加密后写 {@code password_enc}，AAD 绑定行 id；
 * 对外返回的数据源永远不含明文或密文，只给 {@code passwordSet}。
 * 连接池参数按数据源单独保存，空字段回落到 {@code cairn.pool.*} 默认值。
 */
@Service
public class DataSourceService {

    private static final Logger log = LoggerFactory.getLogger(DataSourceService.class);

    private final CairnDataSourceMapper mapper;
    private final DataSourceConfig.PoolSettings defaultPool;
    private final SecretCipher cipher;
    private final PublishedModels publishedModels;
    /** 注册表变更（创建/更新/删除）后回调；{@link DataSourceRuntime} 用它热更新连接池。 */
    private final java.util.List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();

    /** 一次注册表变更。 */
    public record Change(String kind, String name) {
    }

    /** 注册监听（{@link DataSourceRuntime#initialize()} 调）。 */
    public void addChangeListener(Consumer<Change> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /** 运行态摘要（当前生效的数据源与最近一次热更新错误），由 {@link DataSourceRuntime} 设置。 */
    private volatile java.util.function.Supplier<Map<String, Object>> runtimeStatus;

    public void setRuntimeStatus(java.util.function.Supplier<Map<String, Object>> supplier) {
        this.runtimeStatus = supplier;
    }

    public DataSourceService(CairnDataSourceMapper mapper,
                             CairnProperties props,
                             SecretCipher cipher,
                             PublishedModels publishedModels) {
        this.mapper = mapper;
        this.defaultPool = props == null || props.pool() == null
                ? DataSourceConfig.PoolSettings.defaults()
                : props.pool().toSettings();
        this.cipher = cipher == null ? LocalMasterKeyCipher.Unavailable.INSTANCE : cipher;
        this.publishedModels = publishedModels;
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

    /**
     * 数据源注册表状态指纹（含软删除行与密文摘要），供多实例同步判断是否需要重建连接池。
     *
     * <p>只返回摘要，不暴露明文或密文；随机 IV 让每次改密码后的密文不同，
     * 因此密码变化也会产生新指纹。
     */
    public String stateFingerprint() {
        List<CairnDataSource> rows = mapper.selectList(new LambdaQueryWrapper<CairnDataSource>()
                .orderByAsc(CairnDataSource::getId));
        StringBuilder sb = new StringBuilder();
        for (CairnDataSource r : rows) {
            sb.append(com.liusongbo.cairn.web.util.Fingerprints.canonical(
                    r.getId(), r.getName(), r.getJdbcUrl(), r.getUsername(), r.getDialect(),
                    r.getDescription(), r.getPasswordEnc(), r.getPasswordAlg(),
                    r.getPasswordKeyId(), r.getPasswordUpdatedAt(), r.getPoolMaxSize(),
                    r.getPoolMinIdle(), r.getPoolConnectionTimeoutMs(),
                    r.getPoolIdleTimeoutMs(), r.getPoolMaxLifetimeMs(), r.getRev(),
                    r.getUpdatedBy(), r.getUpdatedAt(), r.getDeletedAt()));
        }
        return com.liusongbo.cairn.web.util.Fingerprints.sha256(sb.toString());
    }

    /** 通知监听者：注册表变了。监听器异常不影响已完成的写库与接口响应。 */
    private void notifyChanged(String kind, String name) {
        for (Consumer<Change> l : listeners) {
            try {
                l.accept(new Change(kind, name));
            } catch (RuntimeException e) {
                log.warn("数据源变更监听器执行失败（{} {}）：{}", kind, name, e.getMessage());
            }
        }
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

    // ── 配置台的数据源视图 ──

    // ── 数据源 ──

    public Map<String, Object> listDataSources() {
        List<Map<String, Object>> arr = new ArrayList<>();
        var registered = list();
        for (var e : registered) {
            arr.add(dsJson(e));
        }
        var used = publishedModels == null ? new TreeSet<String>() : publishedModels.referencedPrefixes();
        var names = new TreeSet<String>();
        for (var e : registered) {
            names.add(e.name());
        }
        List<Map<String, Object>> refs = new ArrayList<>();
        for (String u : used) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("prefix", u);
            n.put("registered", names.contains(u));
            refs.add(n);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("datasources", arr);
        out.put("referenced", refs);
        out.put("wildcardFallback", names.contains("*"));
        var status = runtimeStatus;
        if (status != null) {
            try {
                Map<String, Object> runtime = status.get();
                if (runtime != null) {
                    out.putAll(runtime);
                }
            } catch (RuntimeException e) {
                log.warn("读取数据源运行态失败：{}", e.getMessage());
            }
        }
        return out;
    }

    private static Map<String, Object> dsJson(Entry e) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", e.id());
        n.put("name", e.name());
        n.put("jdbcUrl", e.jdbcUrl());
        n.put("username", e.username());
        n.put("dialect", e.dialect());
        n.put("description", e.description());
        n.put("rev", e.rev());
        n.put("updatedBy", e.updatedBy());
        // 密码的明文与密文都永不返回，只返回状态
        n.put("passwordSet", e.passwordSet());
        AdminSupport.putIfNotNull(n, "passwordKeyId", e.passwordKeyId());
        if (e.passwordUpdatedAt() != null) {
            n.put("passwordUpdatedAt", e.passwordUpdatedAt().toString());
        }
        n.put("pool", poolJson(e));
        return n;
    }

    private static Map<String, Object> poolJson(Entry e) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("maxSize", e.poolMaxSize());
        p.put("minIdle", e.poolMinIdle());
        p.put("connectionTimeoutMs", e.poolConnectionTimeoutMs());
        p.put("idleTimeoutMs", e.poolIdleTimeoutMs());
        p.put("maxLifetimeMs", e.poolMaxLifetimeMs());
        return p;
    }

    public Map<String, Object> createDataSource(DataSourceCreateRequest req) {
        String name = AdminSupport.requireText(req.name(), "name");
        String url = AdminSupport.requireText(req.jdbcUrl(), "jdbcUrl");
        String dialect = AdminSupport.textOr(req.dialect(), "mysql");
        String user = AdminSupport.textOr(req.username(), "");
        String desc = AdminSupport.textOr(req.description(), "");
        String by = CairnIamSupport.actorOr(req.by(), "console");
        var pool = poolInput(req.poolMaxSize(), req.poolMinIdle(),
                req.poolConnectionTimeoutMs(), req.poolIdleTimeoutMs(),
                req.poolMaxLifetimeMs());

        long id = create(name, url, user, dialect, desc,
                req.password(), pool, by);
        var created = byName(name);
        notifyChanged("create", name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", name);
        out.put("passwordSet", created != null && created.passwordSet());
        if (created != null) {
            out.put("pool", poolJson(created));
        }
        return out;
    }

    public Map<String, Object> updateDataSource(String name, DataSourceUpdateRequest req)
            {
        var existing = byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        String newName = req.name() == null ? existing.name() : req.name();
        String url = req.jdbcUrl() == null ? existing.jdbcUrl() : req.jdbcUrl();
        String dialect = req.dialect() == null ? existing.dialect() : req.dialect();
        String user = req.username() == null ? existing.username() : req.username();
        String desc = req.description() == null ? existing.description() : req.description();
        int rev = req.rev() == null ? existing.rev() : req.rev();
        String by = CairnIamSupport.actorOr(req.by(), "console");
        var pool = poolInput(req.poolMaxSize(), req.poolMinIdle(),
                req.poolConnectionTimeoutMs(), req.poolIdleTimeoutMs(),
                req.poolMaxLifetimeMs());

        int next = update(existing.id(), newName, url, user, dialect,
                desc, req.password(), pool, rev, by);
        notifyChanged("update", newName);
        var updated = byName(newName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rev", next);
        out.put("name", newName);
        out.put("passwordSet", updated != null && updated.passwordSet());
        if (updated != null) {
            out.put("pool", poolJson(updated));
        }
        if (req.password() != null) {
            out.put("note", req.password().isBlank()
                    ? "密码已清除。" : "密码已加密保存。");
        }
        return out;
    }

    private static PoolInput poolInput(Integer maxSize, Integer minIdle,
                                                       Long connectionTimeoutMs,
                                                       Long idleTimeoutMs,
                                                       Long maxLifetimeMs) {
        return new PoolInput(maxSize, minIdle, connectionTimeoutMs,
                idleTimeoutMs, maxLifetimeMs);
    }

    public Map<String, Object> deleteDataSource(String name) {
        var existing = byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        delete(name);
        notifyChanged("delete", name);
        return AdminSupport.map("status", "deleted", "name", name);
    }

    public Map<String, Object> testDataSource(String name) {
        var existing = byName(name);
        if (existing == null) {
            throw new RequestValidationException(404, "not_found", "数据源不存在：" + name);
        }
        var r = test(existing);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("elapsedMs", r.elapsedMs());
        AdminSupport.putIfNotNull(out, "product", r.product());
        out.put("message", r.message());
        out.put("passwordSet", existing.passwordSet());
        return out;
    }


}
