package com.cairn.runtime.spring;

import com.cairn.spec.auth.Principal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 查询语义层的 HTTP 端点。
 *
 * <h2>身份从哪里来</h2>
 *
 * <p>本服务**不做认证**。它信任调用方传来的身份头
 * （{@code X-Cairn-User}、{@code X-Cairn-Roles}、{@code X-Cairn-Attr-*}）。
 *
 * <p>这是刻意的：认证是网关的职责，语义层不该重新发明一套。
 * 但**部署时必须把它放在可信网关之后** —— 否则任何人都能伪造身份头。
 * 启动时会打一条 WARN 说明这一点。
 *
 * <h2>为什么状态码由 Service 决定</h2>
 *
 * <p>「拒绝是 422 不是 500」是一条业务规则，不是 HTTP 细节。
 * 放在控制器里的话，换一个外壳（MCP、gRPC）就得再判断一次，
 * 而两处判断迟早会不一致 —— 那时同一个查询在两个入口得到不同的结论。
 */
@RestController
public class CairnQueryController {

    private static final com.fasterxml.jackson.databind.ObjectWriter WRITER =
            new com.fasterxml.jackson.databind.ObjectMapper().writer();

    private final CairnQueryService service;

    public CairnQueryController(CairnQueryService service) {
        this.service = service;
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> health() {
        return Map.of("status", "ok");
    }

    @PostMapping(value = "/compile", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> compile(@RequestBody(required = false) byte[] raw,
                                          HttpServletRequest request) {
        return toResponse(service.compile(parse(raw), principalFrom(request)));
    }

    @PostMapping(value = "/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> query(@RequestBody(required = false) byte[] raw,
                                        HttpServletRequest request) {
        return toResponse(service.query(parse(raw), principalFrom(request)));
    }

    /**
     * 列出可用的模型。
     *
     * <p>不列出版本细节 —— 那是配置管理端点的事。这里只告诉调用方
     * 「你能查哪些模型」，用于 /query 的 model 参数。
     */
    @GetMapping(value = "/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public String models() throws Exception {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        if (!service.dynamicModels()) {
            out.put("dynamic", false);
            out.put("note", "当前以文件模式运行，只有一个模型");
            return WRITER.writeValueAsString(out);
        }
        out.put("dynamic", true);
        // 需要 store 才能列 —— 由 ModelAdminServer 提供完整列表，
        // 这里只报告「是动态模式」，避免重复实现
        out.putArray("models");
        return WRITER.writeValueAsString(out);
    }

    // ────────────────────────────────────────────────────────

    private static JsonNode parse(byte[] raw) {
        try {
            return CairnQueryService.readTree(raw);
        } catch (IllegalArgumentException e) {
            // 由 Service 的 parseQuery 统一转成 400；这里返回一个空对象，
            // 让 parseQuery 报「请求体必须是 JSON 对象」而不是 NPE
            return JsonNodeFactory.instance.objectNode();
        }
    }

    /**
     * 把服务的结果转成响应。
     *
     * <p><b>用 String 而不是 JsonNode 交给 Spring 序列化</b> ——
     * Spring Boot 4 的 web 层用 Jackson 3（{@code tools.jackson}），
     * 而 Cairn 的代码用 Jackson 2（{@code com.fasterxml.jackson}）。
     * 把 Jackson 2 的 {@code JsonNode} 交给 Jackson 3 序列化，
     * 得到的不是 JSON 内容而是这个节点的**类型元数据**
     * （{@code {"containerNode":true,"nodeType":"OBJECT",...}}）——
     * 一个 200 响应，body 完全不对。
     *
     * <p>自己序列化成字符串就绕开了这个不兼容。代价是 Content-Type
     * 要在这里显式声明（已经通过 produces 声明了）。
     */
    private static ResponseEntity<String> toResponse(CairnQueryService.Result r) {
        try {
            return ResponseEntity.status(r.httpStatus())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(WRITER.writeValueAsString(r.body()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return ResponseEntity.internalServerError()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"status\":\"error\",\"code\":\"serialize\","
                            + "\"message\":\"响应序列化失败\"}");
        }
    }

    /**
     * 从请求头取身份。
     *
     * <p><b>不做认证</b> —— 信任上游网关注入的头。见类注释。
     */
    static Principal principalFrom(HttpServletRequest request) {
        String user = request.getHeader("X-Cairn-User");
        if (user == null || user.isBlank()) {
            return Principal.anonymous();
        }
        Set<String> roles = new LinkedHashSet<>();
        String roleHeader = request.getHeader("X-Cairn-Roles");
        if (roleHeader != null) {
            for (String r : roleHeader.split(",")) {
                if (!r.isBlank()) {
                    roles.add(r.trim());
                }
            }
        }
        Map<String, String> attrs = new LinkedHashMap<>();
        // 遍历所有头，找 x-cairn-attr- 前缀。
        //
        // 大小写统一转小写 —— 否则 X-Cairn-Attr-Region 匹配不上前缀，
        // 属性静默丢失，而丢属性的后果是「没有过滤条件」，也就是全放行。
        var names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String k = names.nextElement();
            if (k == null || !k.toLowerCase(Locale.ROOT).startsWith("x-cairn-attr-")) {
                continue;
            }
            // HTTP 头只能是 ASCII（RFC 7230）。属性值里常有中文
            // （region=华东），所以约定用 URL 编码传。
            // 解码失败时保留原值 —— 那说明调用方直接传了 ASCII，
            // 不该因为我们多解一次就丢掉它。
            String raw = request.getHeader(k);
            if (raw == null) {
                continue;
            }
            attrs.put(k.substring("X-Cairn-Attr-".length()).toLowerCase(Locale.ROOT),
                    urlDecode(raw));
        }
        return new Principal(user, roles, attrs);
    }

    private static String urlDecode(String s) {
        try {
            return java.net.URLDecoder.decode(s, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
