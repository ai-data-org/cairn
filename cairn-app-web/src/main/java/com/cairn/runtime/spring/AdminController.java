package com.cairn.runtime.spring;

import com.cairn.runtime.config.ModelAdminServer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * 配置台的 Servlet 入口。
 *
 * <p>只有三个方法，每个都是「把请求转给现有 handler」。路由细节
 * （27 条路径、方法判定、404 与 405 的区分）仍在
 * {@link ModelAdminServer#handle} 里 —— 那是被测试覆盖过的，
 * 而且它的错误响应格式（{@code {status,code,message,details}}）
 * 是前端与调用方依赖的契约。
 *
 * <p><b>为什么用通配 {@code /**} 而不是逐条 {@code @GetMapping}</b>：
 * 逐条声明意味着同一个路径要在两处维护（Spring 的注解与 handler 里的
 * if 判断），迟早会不一致。而这里真正的价值是把 Cairn 放进 Spring 的
 * 生命周期里，不是把路由表搬一遍。
 */
@RestController
public class AdminController {

    private final ModelAdminServer server;

    public AdminController(ModelAdminServer server) {
        this.server = server;
    }

    /** 配置台 API。 */
    @RequestMapping("/admin/**")
    public void admin(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        server.handle(AdminSpringConfig.requestOf(request),
                AdminSpringConfig.responseOf(response));
    }

    /** 前端静态资源（含 SPA 回退到 index.html）。 */
    @RequestMapping("/console/**")
    public void console(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        server.handleStatic(AdminSpringConfig.requestOf(request),
                AdminSpringConfig.responseOf(response));
    }

    /** 不带斜杠的 {@code /console} 也要能进 —— 用户手敲地址时不会加斜杠。 */
    @RequestMapping("/console")
    public void consoleRoot(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        response.sendRedirect(request.getContextPath() + "/console/");
    }
}
