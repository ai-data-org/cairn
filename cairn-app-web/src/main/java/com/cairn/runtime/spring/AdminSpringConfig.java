package com.cairn.runtime.spring;

import com.cairn.runtime.config.AdminRequest;
import com.cairn.runtime.config.AdminResponse;
import com.cairn.runtime.config.ModelAdminServer;
import com.cairn.runtime.web.GlobalExceptionHandler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 配置台的 Spring 装配。
 *
 * <h2>为什么是「适配器」而不是「重写控制器」</h2>
 *
 * <p>{@link ModelAdminServer} 里那 50 个 handler 是四年迭代里被真实问题
 * 磨出来的 —— 每一条注释背后都是一次「看起来对、其实错了」的事故。
 * 把它们逐个改写成 {@code @RestController} 需要重写 4000 行，
 * 而重写的风险不是「写得慢」，是**把那些被注释记录下来的教训丢掉**。
 *
 * <p>所以只换最外面一层：一个通配的 Servlet 映射把所有 {@code /admin/**}
 * 与 {@code /console/**} 请求交给现有的 {@code handle()} / {@code handleStatic()}，
 * 把 {@code HttpServletRequest} 包成 {@link AdminRequest}。
 *
 * <h2>这样得到什么、没得到什么</h2>
 *
 * <p><b>得到</b>：Spring Boot 的生命周期、优雅停机、actuator、外部化配置、
 * 可执行 jar、统一的访问日志。这些是企业部署真正需要的东西。
 *
 * <p><b>没得到</b>：参数绑定与 Bean Validation 的便利。那需要把每个 handler
 * 的签名改成强类型 DTO —— 可以做，但应当**逐步**做，一次一个端点，
 * 每次都有测试守着。一次性重写等于把「已经验证过的」换成「看起来更整齐的」。
 */
@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
// 扫两个包：控制器所在的 spring 包，以及统一异常处理所在的 web 包
// （阶段 0 的地基，见 docs/plans/endpoint-to-spring-mvc.md）
@ComponentScan(basePackageClasses = {AdminController.class, GlobalExceptionHandler.class})
public class AdminSpringConfig {

    /** 由 {@code ModelAdminServer.start()} 注册进来。 */
    @Bean
    public AdminController adminController(ModelAdminServer server) {
        return new AdminController(server);
    }

    // ────────────────────────────────────────────────────────
    // Servlet ↔ AdminRequest / AdminResponse 适配
    // ────────────────────────────────────────────────────────

    /** 把 {@code HttpServletRequest} 包成 {@link AdminRequest}。 */
    public static AdminRequest requestOf(HttpServletRequest request) {
        return requestOf(request, request.getRequestURI());
    }

    /**
     * 同上，但指定路径。用于 {@code /api/v1/**} 兜底时把路径映射回
     * 老分派认识的 {@code /admin/**}。
     */
    public static AdminRequest requestOf(HttpServletRequest request, String path) {
        return new AdminRequest() {
            @Override
            public String method() {
                return request.getMethod();
            }

            @Override
            public String path() {
                return path;
            }

            @Override
            public InputStream body() throws IOException {
                return request.getInputStream();
            }

            @Override
            public String header(String name) {
                return request.getHeader(name);
            }

            @Override
            public List<String> headerNames() {
                return new ArrayList<>(Collections.list(request.getHeaderNames()));
            }

            @Override
            public String query() {
                return request.getQueryString();
            }

            @Override
            public AdminResponse response() {
                throw new IllegalStateException(
                        "响应由控制器提供，不经 AdminRequest");
            }
        };
    }

    /** 把 {@code HttpServletResponse} 包成 {@link AdminResponse}。 */
    public static AdminResponse responseOf(HttpServletResponse response) {
        return new AdminResponse() {
            @Override
            public void status(int code) {
                response.setStatus(code);
            }

            @Override
            public void header(String name, String value) {
                response.addHeader(name, value);
            }

            @Override
            public OutputStream body() throws IOException {
                return response.getOutputStream();
            }
        };
    }
}
