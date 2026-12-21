package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.exec.DataSourceConfig;
import com.liusongbo.cairn.exec.DataSources;
import com.liusongbo.cairn.exec.HikariPooledDataSources;
import com.liusongbo.cairn.exec.QueryRunner;
import com.liusongbo.cairn.exec.SwappableDataSources;
import com.liusongbo.cairn.spec.emit.SqlDialect;
import com.liusongbo.cairn.web.config.CairnProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 运行中生效的业务数据源：注册表热更新的单一入口。
 *
 * <h2>为什么要有一个运行时持有者</h2>
 *
 * <p>模型、策略、本体在配置台改完都立即生效（{@link PolicyRuntime}、
 * {@link OntologyRuntime}），数据源不应例外。{@link QueryRunner} 与
 * {@link BusinessDataSource}（发布前表/闭包表校验）都通过这里取连接；
 * 配置台保存、改名、删除数据源后，{@link DataSourceService} 的变更通知会调用
 * {@link #reload()} 重建连接池并原子替换，无需重启。
 *
 * <h2>回落到环境变量通配数据源</h2>
 *
 * <p>注册表里有可用的数据源时以注册表为准；注册表为空时回落到
 * {@code cairn.jdbc.*}（单通配数据源 {@code "*"}）。这个回落是动态的：
 * 启动时没有登记任何数据源，之后在配置台登记一个，查询立刻可用；
 * 把最后一个删掉，又回到环境变量通配（如果配置了）。
 *
 * <h2>切换顺序</h2>
 *
 * <ol>
 *   <li>先在锁外构建新池（构建失败时旧池原样保留，配置库里的写入不受影响）；</li>
 *   <li>原子替换 {@link SwappableDataSources} 里的引用；</li>
 *   <li>在锁外关闭被替换的旧池。</li>
 * </ol>
 */
@Component
public class DataSourceRuntime {

    private static final Logger log = LoggerFactory.getLogger(DataSourceRuntime.class);

    private final Supplier<DataSourceService> storeSupplier;
    private final CairnProperties props;
    private final String configuredDialect;
    private final Supplier<DataSources> fallbackSupplier;
    private final SwappableDataSources swappable =
            new SwappableDataSources(new DataSources(List.of()));
    private final QueryRunner runner;
    private final ReentrantLock reloadLock = new ReentrantLock();
    private final AtomicBoolean listenerRegistered = new AtomicBoolean();
    private final List<Consumer<DataSourceRuntime>> reloadListeners = new CopyOnWriteArrayList<>();

    /** 当前注册表派生实例的池（null = 当前回落到环境变量通配或为空）。 */
    private volatile HikariPooledDataSources registryPool;
    private volatile boolean registryDriven;
    /** 环境变量回落池：仅在注册表为空时按需构建；切到注册表后关闭。 */
    private volatile DataSources fallback;
    private volatile String lastReloadError;
    /** 最近一次成功应用到运行态的数据源注册表指纹（多实例同步用；null = 尚未加载）。 */
    private volatile String appliedFingerprint;

    @Autowired
    public DataSourceRuntime(ObjectProvider<DataSourceService> storeProvider,
                             CairnProperties props,
                             @Value("${cairn.admin-dialect:postgresql}") String configuredDialect) {
        this(storeProvider::getIfAvailable, props, configuredDialect, null);
    }

    /**
     * 测试/嵌入用构造器：直接给注册表服务与可选的回落数据源。
     */
    public DataSourceRuntime(DataSourceService store, CairnProperties props,
                             String configuredDialect,
                             Supplier<DataSources> fallbackSupplier) {
        this(() -> store, props, configuredDialect, fallbackSupplier);
    }

    private DataSourceRuntime(Supplier<DataSourceService> storeSupplier,
                              CairnProperties props,
                              String configuredDialect,
                              Supplier<DataSources> fallbackSupplier) {
        this.storeSupplier = storeSupplier;
        this.props = props;
        this.configuredDialect = configuredDialect == null ? "postgresql" : configuredDialect;
        this.fallbackSupplier = fallbackSupplier;
        this.runner = new QueryRunner(swappable);
    }

    /** 查询执行用的 runner。始终非 null；无可用数据源时由查询服务返回 503。 */
    public QueryRunner runner() {
        return runner;
    }

    /**
     * 启动初始化：注册变更监听并应用一次注册表。
     *
     * <p>必须在 Spring 容器就绪后调用（{@code Main} 与 {@code CairnApplication.start}
     * 都会调）。重复调用等价于一次 {@link #reload()}。
     */
    public void initialize() {
        attach();
        reload();
    }

    /**
     * 以调用方给定的执行器（测试/嵌入）为起点：沿用它的数据源表，
     * 之后配置台变更注册表时仍会热替换到注册表配置。
     */
    public void seed(QueryRunner template) {
        attach();
        DataSources initial = template == null ? new DataSources(List.of()) : template.sources();
        swappable.swap(initial);
        this.fallback = initial;
        this.registryDriven = false;
        this.lastReloadError = null;
        this.appliedFingerprint = fingerprintOf(storeSupplier.get());
    }

    /**
     * 多实例同步用：若数据库里的数据源注册表相对本实例已应用的版本有变化，则重建连接池。
     *
     * <p>比较的是注册表状态指纹（含软删除与密文摘要），未变化时不建池、不打扰现有连接。
     *
     * @return 本次是否实际热替换成功
     */
    public boolean refreshIfChanged() {
        String fp = fingerprintOf(storeSupplier.get());
        if (fp == null || fp.equals(appliedFingerprint)) {
            return false;
        }
        return reload();
    }

    private static String fingerprintOf(DataSourceService store) {
        if (store == null) {
            return null;
        }
        try {
            return store.stateFingerprint();
        } catch (RuntimeException e) {
            log.warn("读取数据源注册表状态失败：{}", e.getMessage());
            return null;
        }
    }

    private void attach() {
        DataSourceService store = storeSupplier.get();
        if (store != null) {
            store.setRuntimeStatus(this::status);
            if (listenerRegistered.compareAndSet(false, true)) {
                store.addChangeListener(change -> reload());
            }
        }
    }

    /** 每次热替换成功后回调（用于同步默认方言）。 */
    public void addReloadListener(Consumer<DataSourceRuntime> listener) {
        if (listener != null) {
            reloadListeners.add(listener);
        }
    }

    /**
     * 依据当前注册表重建连接池并热替换。
     *
     * @return 本次是否实际替换了（建池失败时为 false，旧池保留）
     */
    public boolean reload() {
        boolean ok;
        reloadLock.lock();
        try {
            DataSourceService store = storeSupplier.get();
            String fp = fingerprintOf(store);
            List<DataSourceConfig> configs;
            try {
                configs = store == null ? List.of() : store.toConfigs();
            } catch (RuntimeException e) {
                lastReloadError = "读数据源注册表失败：" + e.getMessage();
                log.warn("读数据源注册表失败，保留当前连接池：{}", e.getMessage());
                return false;
            }

            // 以「注册表里有没有行」为准：有行但全都缺密码/解密失败时，
            // 也不能偷偷回落到环境变量把查询指到另一个库。
            boolean drivenByRegistry = !configs.isEmpty();
            if (!drivenByRegistry && store != null) {
                try {
                    drivenByRegistry = !store.list().isEmpty();
                } catch (RuntimeException e) {
                    drivenByRegistry = false;
                }
            }
            HikariPooledDataSources nextPool = null;
            DataSources next;
            try {
                if (drivenByRegistry) {
                    nextPool = new HikariPooledDataSources(configs);
                    next = nextPool;
                } else {
                    DataSources env = fallback;
                    if (env == null) {
                        env = resolveFallback();
                        fallback = env;
                    }
                    next = env;
                }
            } catch (RuntimeException e) {
                // 新配置建池失败：旧池保留，错误记下来并暴露给控制台
                lastReloadError = "按数据源注册表重建连接池失败：" + e.getMessage();
                log.error("按数据源注册表重建连接池失败，保留当前连接池：{}", e.getMessage());
                return false;
            }

            swappable.swap(next);
            HikariPooledDataSources prevPool = this.registryPool;
            this.registryPool = nextPool;
            this.registryDriven = drivenByRegistry;
            this.lastReloadError = null;
            this.appliedFingerprint = fp;

            // 只有被换下来的注册表池才需要关；回落到环境变量的池复用同一个实例
            if (prevPool != null && prevPool != next) {
                closeQuietly(prevPool);
            }
            if (drivenByRegistry && fallback != null) {
                // 切到注册表后不再需要环境变量通配池；以后再回落时重新构建
                DataSources env = fallback;
                fallback = null;
                if (env != next && env instanceof AutoCloseable c) {
                    closeQuietly(c);
                }
            }
            logReload(next, drivenByRegistry);
            ok = true;
        } finally {
            reloadLock.unlock();
        }
        if (ok) {
            for (Consumer<DataSourceRuntime> l : reloadListeners) {
                try {
                    l.accept(this);
                } catch (RuntimeException e) {
                    log.warn("数据源热更新监听器执行失败：{}", e.getMessage());
                }
            }
        }
        return ok;
    }

    private DataSources resolveFallback() {
        if (fallbackSupplier != null) {
            DataSources f = fallbackSupplier.get();
            return f == null ? new DataSources(List.of()) : f;
        }
        if (props == null) {
            return new DataSources(List.of());
        }
        try {
            return props.dataSources();
        } catch (RuntimeException e) {
            log.warn("环境变量业务库数据源不可用：{}", e.getMessage());
            return new DataSources(List.of());
        }
    }

    /** 当前生效的数据源表（只读视图）。 */
    public DataSources current() {
        return swappable.current();
    }

    /** 当前是否由数据源注册表驱动（false = 环境变量通配或空）。 */
    public boolean registryDriven() {
        return registryDriven;
    }

    /** 最近一次热更新失败的原因；成功或未失败时为 null。 */
    public String lastReloadError() {
        return lastReloadError;
    }

    /** 控制台数据源页展示的运行态摘要。 */
    public Map<String, Object> status() {
        DataSources cur = current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("activeDatasources", List.copyOf(cur.names()));
        out.put("activeDialect", activeDialect());
        out.put("registryDriven", registryDriven);
        out.put("reloadError", lastReloadError);
        return out;
    }

    /** 当前生效的方言：注册表只有一个方言时用它，否则回落到配置的方言。 */
    public String activeDialect() {
        SqlDialect d = registryDialect();
        return (d != null ? d : SqlDialect.of(configuredDialect)).name();
    }

    public SqlDialect activeSqlDialect() {
        SqlDialect d = registryDialect();
        return d != null ? d : SqlDialect.of(configuredDialect);
    }

    /**
     * 注册表驱动的方言；未由注册表驱动或注册表里方言不唯一（或为空）时返回 null。
     */
    public SqlDialect registryDialect() {
        DataSources cur = current();
        if (!registryDriven || cur.isEmpty()) {
            return null;
        }
        Set<SqlDialect> dialects = new LinkedHashSet<>();
        for (String name : cur.names()) {
            var c = cur.config(name);
            if (c != null) {
                dialects.add(c.dialect());
            }
        }
        if (dialects.size() == 1) {
            return dialects.iterator().next();
        }
        if (dialects.size() > 1) {
            log.warn("注册表里的数据源方言不一致：{}。请求必须显式指定 dialect。", dialects);
        }
        return null;
    }

    /** 给 {@link BusinessDataSource} 用的按名开连接。 */
    public Connection open(String name) {
        try {
            return current().connect(name);
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** 给 {@link BusinessDataSource} 用的按名取方言。 */
    public String dialectOf(String name) {
        var c = current().config(name);
        return c == null ? configuredDialect : c.dialect().name();
    }

    /** 停止时关闭当前仍持有的池。 */
    @PreDestroy
    public void close() {
        reloadLock.lock();
        try {
            HikariPooledDataSources prev = this.registryPool;
            this.registryPool = null;
            this.registryDriven = false;
            swappable.swap(new DataSources(List.of()));
            if (prev != null) {
                closeQuietly(prev);
            }
            DataSources env = this.fallback;
            this.fallback = null;
            if (env instanceof AutoCloseable c) {
                closeQuietly(c);
            }
        } finally {
            reloadLock.unlock();
        }
    }

    private static void logReload(DataSources next, boolean registryDriven) {
        if (next.isEmpty()) {
            log.warn("当前没有可用的业务数据源，/query 将返回 503，只能用 /compile。");
            return;
        }
        if (registryDriven) {
            log.info("数据源已热更新为注册表配置：{}", List.copyOf(next.names()));
        } else {
            log.info("数据源已热更新为环境变量通配配置：{}", List.copyOf(next.names()));
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception e) {
            log.warn("关闭旧数据源连接池失败：{}", e.getMessage());
        }
    }
}
