package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;

/**
 * 前端静态资源托管（含 SPA 回退到 index.html）。
 *
 * <p>从 classpath 的 {@code /console/} 找 —— 构建时把 dist 拷进去。
 * 找不到时返回明确提示，而不是 404 —— 那会让人以为服务挂了。
 */
@RestController
public class ConsoleController {

    @RequestMapping("/console")
    public ResponseEntity<Void> root(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, request.getContextPath() + "/console/")
                .build();
    }

    @RequestMapping("/console/{*path}")
    public ResponseEntity<?> serve(@PathVariable String path) throws IOException {
        String p = path.startsWith("/") ? path.substring(1) : path;
        if (p.isEmpty()) {
            p = "index.html";
        }
        byte[] body = readResource("/console/" + p);
        String contentType = contentTypeOf(p);
        if (body == null) {
            if (p.contains(".")) {
                // 先确认前端到底建没建：前端没构建时 assets/*.js 同样不存在，
                // 返回 404 会让人以为「路径写错了」，而真正的原因是 no_console。
                if (readResource("/console/index.html") == null) {
                    return noConsole();
                }
                // 有扩展名但找不到 → 真的没有这个文件
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Result.error("not_found", "静态资源不存在：" + p));
            }
            // 没有扩展名 → SPA 路由，交给 index.html
            body = readResource("/console/index.html");
            contentType = "text/html; charset=utf-8";
            if (body == null) {
                return noConsole();
            }
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .body(body);
    }

    /** 前端产物不存在时的明确提示 —— 不是 404，那会让人以为服务挂了。 */
    private static ResponseEntity<?> noConsole() {
        String msg = "前端未构建。在 cairn-console 目录执行 npm run build，"
                + "然后把 dist 内容放到 classpath 的 /console/ 下。";
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Result.error("no_console", msg));
    }

    private static byte[] readResource(String name) {
        try (InputStream in = ConsoleController.class.getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }

    private static String contentTypeOf(String path) {
        if (path.endsWith(".html")) return "text/html; charset=utf-8";
        if (path.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (path.endsWith(".css")) return "text/css; charset=utf-8";
        if (path.endsWith(".svg")) return "image/svg+xml";
        if (path.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }
}
