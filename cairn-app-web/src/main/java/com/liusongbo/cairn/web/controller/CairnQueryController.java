package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.spec.auth.Principal;
import com.liusongbo.cairn.web.security.CairnIamSupport;
import com.liusongbo.cairn.web.service.CairnQueryService;
import org.springframework.beans.factory.annotation.Value;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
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
import com.liusongbo.cairn.web.http.Result;

/**
 * 查询语义层的 HTTP 端点。
 *
 * <h2>身份从哪里来</h2>
 *
 * <p>默认模式（{@code cairn.iam.enabled=false}）本服务**不做认证**，信任调用方传来的身份头
 * （{@code X-Cairn-User}、{@code X-Cairn-Roles}、{@code X-Cairn-Attr-*}）。
 * 这是刻意的：认证是网关的职责，语义层不该重新发明一套。
 * 但**部署时必须把它放在可信网关之后** —— 否则任何人都能伪造身份头。
 * 启动时会打一条 WARN 说明这一点。
 *
 * <p>开启 iam-platform 集成（{@code CAIRN_IAM_ENABLED=true}，ADR-0038）后，
 * 身份只来自已认证主体（Bearer 内省或浏览器会话），{@code X-Cairn-*} 头被完全忽略。
 *
 * <h2>为什么状态码由 Service 决定</h2>
 *
 * <p>「拒绝是 422 不是 500」是一条业务规则，不是 HTTP 细节。
 * 放在控制器里的话，换一个外壳（MCP、gRPC）就得再判断一次，
 * 而两处判断迟早会不一致 —— 那时同一个查询在两个入口得到不同的结论。
 */
@RestController
public class CairnQueryController {

    private final CairnQueryService service;
    private final boolean iamEnabled;

    public CairnQueryController(CairnQueryService service,
                                @Value("${cairn.iam.enabled:false}") boolean iamEnabled) {
        this.service = service;
        this.iamEnabled = iamEnabled;
    }

    @GetMapping(value = "/health", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, Object> health() {
        return Map.of("status", "ok");
    }

    @PostMapping(value = "/compile", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> compile(@RequestBody(required = false) byte[] raw,
                                            HttpServletRequest request) {
        return toResponse(service.compile(parse(raw), principalFrom(request)));
    }

    @PostMapping(value = "/query", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<JsonNode> query(@RequestBody(required = false) byte[] raw,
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
    public JsonNode models() {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("dynamic", true);
        var arr = out.putArray("models");
        for (String name : service.availableModels()) {
            arr.add(name);
        }
        return out;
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
     * <p>直接返回 Jackson 3 的 {@code JsonNode} 交给 Spring MVC 序列化 ——
     * 不再手工写成字符串。
     */
    private static ResponseEntity<JsonNode> toResponse(CairnQueryService.Result r) {
        return ResponseEntity.status(r.httpStatus())
                .contentType(MediaType.APPLICATION_JSON)
                .body(r.body());
    }

    /**
     * 取身份。
     *
     * <p>IAM 开启时只认已认证主体（Bearer 内省或浏览器会话），
     * 并**忽略** {@code X-Cairn-*} 头 —— 否则任何人都能伪造身份。
     * IAM 关闭时保持旧的请求头读取行为。
     */
    Principal principalFrom(HttpServletRequest request) {
        if (iamEnabled) {
            return CairnIamSupport.currentPrincipal();
        }
        return legacyPrincipalFrom(request);
    }

    /**
     * 从请求头取身份。
     *
     * <p>仅在 IAM 关闭时使用：<b>不做认证</b> —— 信任上游网关注入的头。见类注释。
     */
    static Principal legacyPrincipalFrom(HttpServletRequest request) {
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
