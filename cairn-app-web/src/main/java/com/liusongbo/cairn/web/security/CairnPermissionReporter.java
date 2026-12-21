package com.liusongbo.cairn.web.security;

import com.liusongboyy.iam.client.IamPermissionReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

import java.util.List;

/**
 * 启动时把 Cairn 的权限清单与导航上报给 IAM（阶段 3）。
 *
 * <h2>失败绝不拦启动</h2>
 *
 * <p>上报是「让管理台知道有哪些权限」，**不是运行时的依赖**：权限判定读的是
 * 令牌内省回来的 {@code PERM_*}，而那份判定依据是 IAM 库里的数据——
 * 上一次上报（或管理员手工灌的种子/审核通过）早就有了。这次上报失败不影响
 * 任何已有权限，也不会让应用起不来。
 *
 * <h2>为什么不异步</h2>
 *
 * <p>{@code ApplicationRunner} 是同步的，上报要几百毫秒。但换来的是
 * 「启动日志里能看到上报结果」。放在启动路径上，日志时序清晰，排查时不会误判。
 * 客户端（{@link IamPermissionReporter}）自带 2s 连接 / 5s 读取超时，不会无限阻塞。
 *
 * <h2>上报是快照</h2>
 *
 * <p>新码进 IAM 的「待审核」，管理员确认后才会出现在角色配置界面；
 * 清单里消失的码 IAM 不会自动下线（需要在管理台手动确认）。
 */
public class CairnPermissionReporter implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CairnPermissionReporter.class);

    /** 上报用的客户端。密钥没配时 bean 不存在（返回 null），此时跳过上报。 */
    private final ObjectProvider<IamPermissionReporter> reporter;

    /** 应用版本。读不到就写 unknown，只用于排障。 */
    private final String appVersion;

    public CairnPermissionReporter(ObjectProvider<IamPermissionReporter> reporter,
                                   String appVersion) {
        this.reporter = reporter;
        this.appVersion = appVersion;
    }

    @Override
    public void run(ApplicationArguments args) {
        IamPermissionReporter client = reporter.getIfAvailable();
        if (client == null) {
            log.info("未配置权限上报客户端（需 cairn.iam.enabled=true 且 IAM_RESOURCE_ID/SECRET），跳过权限上报");
            return;
        }

        List<IamPermissionReporter.Item> items = CairnPermissions.ALL.stream()
                .map(i -> new IamPermissionReporter.Item(
                        i.code(), i.label(), i.kind().name(), i.parent(), i.sensitive()))
                .toList();

        List<IamPermissionReporter.NavEntry> nav = CairnPermissions.NAV.stream()
                .map(n -> new IamPermissionReporter.NavEntry(
                        n.label(), n.path(), n.permission(), n.anyPermission()))
                .toList();

        try {
            IamPermissionReporter.Result r = client.report(appVersion, items, nav);
            if (r.pendingAdded() > 0) {
                // 有待审核的新码：**说清楚要去哪处理**，而不是只报个数字
                log.warn("权限上报完成：{} 个新权限码待审核，请在 IAM 管理台的「权限审核」页确认",
                        r.pendingAdded());
            } else {
                log.info("权限上报完成：{} 个权限码、{} 个导航项，{} 处变更",
                        items.size(), nav.size(), r.updated());
            }
        } catch (RuntimeException e) {
            // **不抛。** 上报失败不影响已有权限，拦启动的代价远大于收益
            log.warn("权限上报失败（不影响启动与已有权限）：{}", e.getMessage());
        }
    }
}
