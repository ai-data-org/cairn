package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.config.CairnProperties;
import com.liusongbo.cairn.web.http.Result;
import com.liusongbo.cairn.web.service.ClusterSync;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** 多实例运行态同步状态（只读，供运维确认各实例已收敛到库里的最新配置）。 */
@RestController
@RequestMapping("/api/v1/cluster")
public class ClusterController {

    private final ClusterSync clusterSync;
    private final CairnProperties props;

    public ClusterController(ClusterSync clusterSync, CairnProperties props) {
        this.clusterSync = clusterSync;
        this.props = props;
    }

    @PreAuthorize("@perm.has('cairn.page.datasources')")
    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("syncCount", clusterSync.syncCount());
        long last = clusterSync.lastSyncAt();
        out.put("lastSyncAt", last == 0 ? null : java.time.Instant.ofEpochMilli(last).toString());
        out.put("syncIntervalMs", props.cluster().syncIntervalMs());
        out.put("syncOnRequest", props.cluster().syncOnRequest());
        out.put("lastError", clusterSync.lastError());
        return Result.ok(out);
    }
}
