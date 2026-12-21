package com.liusongbo.cairn.web.service;

import com.liusongbo.cairn.web.config.CairnProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 多实例运行态一致性：让共享同一个 Cairn 库的多个实例各自收敛到库里的最新配置。
 *
 * <h2>同步哪些状态</h2>
 *
 * <ul>
 *   <li><b>权限策略</b>（{@link PolicyRuntime}）：比较库里的策略 rev；
 *       变了就重新编译并原子替换，坏策略 fail-closed 为全拒。</li>
 *   <li><b>生效本体</b>（{@link OntologyRuntime}）：比较库里「最近发布」的本体版本；
 *       变了就解析并热替换，同时更新概念校验开关。</li>
 *   <li><b>数据源注册表</b>（{@link DataSourceRuntime}）：比较注册表状态指纹
 *       （含软删除与密文摘要）；变了就重建连接池并原子替换、同步默认方言。</li>
 *   <li><b>已发布模型</b>：{@link StoreBackedProvider} 每次从库里读当前发布版本，
 *       缓存键含 versionId，天然跨实例一致，不需要额外失效。</li>
 * </ul>
 *
 * <h2>什么时候同步</h2>
 *
 * <ol>
 *   <li>后台定时轮询（{@code cairn.cluster.sync-interval-ms}，默认 2 秒，&lt;=0 关闭）；</li>
 *   <li>HTTP 请求进入 {@code /query}、{@code /compile}、{@code /models}、
 *       {@code /api/v1/**} 前（{@code cairn.cluster.sync-on-request}，默认开启）——
 *       保证配置台在任一实例保存/发布后，下一个请求在所有实例上都看到新状态。</li>
 * </ol>
 *
 * <p>每次同步只做轻量的元数据读取（策略 rev、生效本体版本、注册表指纹），
 * 没变化时不建池、不重新解析模型、不打扰现有连接。
 */
@Component
public class ClusterSync {

    private static final Logger log = LoggerFactory.getLogger(ClusterSync.class);

    private final DataSourceRuntime dataSourceRuntime;
    private final PolicyRuntime policyRuntime;
    private final OntologyRuntime ontologyRuntime;
    private final CairnProperties props;
    private final ReentrantLock syncLock = new ReentrantLock();
    private volatile long lastSyncAt;
    private volatile String lastError;
    private volatile int syncCount;
    private ScheduledExecutorService scheduler;

    public ClusterSync(DataSourceRuntime dataSourceRuntime,
                       PolicyRuntime policyRuntime,
                       OntologyRuntime ontologyRuntime,
                       CairnProperties props) {
        this.dataSourceRuntime = dataSourceRuntime;
        this.policyRuntime = policyRuntime;
        this.ontologyRuntime = ontologyRuntime;
        this.props = props;
    }

    /** 一次同步的结果：各组件是否实际发生了替换。 */
    public record SyncResult(boolean policyChanged, boolean ontologyChanged,
                             boolean datasourceChanged) {
        public boolean changed() {
            return policyChanged || ontologyChanged || datasourceChanged;
        }
    }

    private static final SyncResult NONE = new SyncResult(false, false, false);

    /** 立即比较库里的状态并应用变化。并发调用串行执行，保证后到的调用看到最新状态。 */
    public SyncResult sync() {
        syncLock.lock();
        try {
            boolean policy = false;
            boolean ontology = false;
            boolean datasources = false;
            String failed = null;
            try {
                policy = policyRuntime.refreshIfChanged();
            } catch (RuntimeException e) {
                failed = "同步策略失败：" + e.getMessage();
                log.warn(failed);
            }
            try {
                ontology = ontologyRuntime.refreshIfChanged();
            } catch (RuntimeException e) {
                failed = "同步本体失败：" + e.getMessage();
                log.warn(failed);
            }
            try {
                datasources = dataSourceRuntime.refreshIfChanged();
            } catch (RuntimeException e) {
                failed = "同步数据源失败：" + e.getMessage();
                log.warn(failed);
            }
            lastSyncAt = System.currentTimeMillis();
            syncCount++;
            lastError = failed;
            if (policy || ontology || datasources) {
                return new SyncResult(policy, ontology, datasources);
            }
            return NONE;
        } finally {
            syncLock.unlock();
        }
    }

    /** 请求进入前调用：按配置决定是否先同步；任何失败都不影响请求本身。 */
    public void syncOnRequest() {
        if (props != null && props.cluster() != null && !props.cluster().syncOnRequest()) {
            return;
        }
        try {
            sync();
        } catch (RuntimeException e) {
            log.warn("同步运行态失败：{}", e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startScheduler() {
        long interval = props == null || props.cluster() == null
                ? 2000 : props.cluster().syncIntervalMs();
        if (interval <= 0 || scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cairn-cluster-sync");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                sync();
            } catch (RuntimeException e) {
                log.warn("定时同步运行态失败：{}", e.getMessage());
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        log.info("多实例运行态同步已启动：间隔 {}ms", interval);
    }

    @PreDestroy
    public void stopScheduler() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** 最近一次同步时间（毫秒时间戳；0 = 尚未同步）。 */
    public long lastSyncAt() {
        return lastSyncAt;
    }

    /** 最近一次同步错误；成功后清空。 */
    public String lastError() {
        return lastError;
    }

    /** 已执行的同步次数（测试/诊断用）。 */
    public int syncCount() {
        return syncCount;
    }
}
