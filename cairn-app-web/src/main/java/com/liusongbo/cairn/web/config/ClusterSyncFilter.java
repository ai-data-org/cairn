package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.web.service.ClusterSync;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 请求进入查询/配置台接口前先做一次多实例运行态同步（见 {@link ClusterSync}）。
 *
 * <p>这样配置台在实例 A 保存策略/发布本体/改数据源后，实例 B 的下一个请求
 * 一定看到新状态，而不依赖轮询间隔的运气。
 */
public class ClusterSyncFilter extends OncePerRequestFilter {

    private final ClusterSync clusterSync;

    public ClusterSyncFilter(ClusterSync clusterSync) {
        this.clusterSync = clusterSync;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        clusterSync.syncOnRequest();
        filterChain.doFilter(request, response);
    }
}
