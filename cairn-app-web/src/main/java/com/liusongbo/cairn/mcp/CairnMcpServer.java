package com.liusongbo.cairn.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import io.modelcontextprotocol.spec.McpStreamableServerTransportProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * MCP 协议层：把 {@link CairnTools} 暴露成标准 MCP 工具（stdio 传输）。
 *
 * <h2>为什么 stdio 而不是 HTTP</h2>
 *
 * <p>MCP 客户端（Claude Desktop / Claude Code）默认按 stdio 起子进程。
 * HTTP 传输需要客户端支持 SSE 或 streamable HTTP —— 那是另一套配置，
 * 而 stdio 是「零配置可用」的那一种。
 *
 * <h2>stdout 是协议专用通道</h2>
 *
 * <p>stdio 传输下 <b>stdout 只能出现 JSON-RPC 消息</b>。任何一行普通日志
 * 混进去，客户端解析失败、整条连接报废，而错误信息只是「parse error」。
 * 本模块的 logback 配置把日志整体转到 stderr（见 logback.xml）。
 *
 * <h2>为什么这些工具都带「不确定性前置」</h2>
 *
 * <p>{@code get_dimensions} 只返回安全的维度、{@code explain_rejection}
 * 返回可重试的替代方案 —— 目的都是让 agent <b>在提问之前</b>就知道
 * 哪些问法会出错。这比「拒绝时给一句错误消息」有用得多：
 * 后者要 agent 先撞墙，前者让它不走那条路。
 */
public final class CairnMcpServer {

    /**
     * 为每次工具调用解析身份的钩子。
     *
     * <p>stdio 下默认匿名（本地可信通道）；HTTP/SSE 下由传输层从认证上下文
     * （IAM 已认证主体，或 IAM 关闭时的 {@code X-Cairn-*} 头）解析后，
     * 经 {@code McpTransportContext} 带进来。**绝不从工具参数取身份** ——
     * 参数是 agent 写的，能被伪造。
     */
    @FunctionalInterface
    public interface PrincipalResolver {
        com.liusongbo.cairn.spec.auth.Principal resolve(McpTransportContext context);
    }

    /** 传输上下文中保存 Cairn 主体（键由其内层使用）。 */
    public static final String PRINCIPAL_KEY = "cairn.principal";

    private static final PrincipalResolver ANONYMOUS =
            ctx -> com.liusongbo.cairn.spec.auth.Principal.anonymous();

    private final java.util.function.Supplier<CairnTools> toolsSupplier;
    private final PrincipalResolver principalResolver;

    public CairnMcpServer(CairnTools tools) {
        this(() -> tools, ANONYMOUS);
    }

    public CairnMcpServer(CairnTools tools, PrincipalResolver principalResolver) {
        this(() -> tools, principalResolver);
    }

    /**
     * 每次工具调用都取当前快照。
     *
     * <p>HTTP/SSE 模式下模型、策略、本体、数据源都可能热更新（配置台发布、
     * 数据源注册表重载），固定一份 {@link CairnTools} 会让 MCP 看到过期配置。
     */
    public CairnMcpServer(java.util.function.Supplier<CairnTools> toolsSupplier,
                          PrincipalResolver principalResolver) {
        this.toolsSupplier = toolsSupplier;
        this.principalResolver = principalResolver == null ? ANONYMOUS : principalResolver;
    }

    private CairnTools tools() {
        CairnTools t = toolsSupplier == null ? null : toolsSupplier.get();
        if (t == null) {
            throw new IllegalStateException("MCP 工具当前不可用：没有可服务的模型");
        }
        return t;
    }

    /**
     * 起 stdio 服务。
     *
     * <p>**不阻塞** —— 返回的 {@link McpSyncServer} 由调用方持有，
     * 进程生命周期的管理（stdio 模式下就是等 stdin 关闭）留给 Main。
     * 这样测试可以手动驱动输入输出，不必起进程。
     *
     * @param in  协议输入。正常是 {@code System.in}
     * @param out 协议输出。正常是 {@code System.out}
     * @param jsonMapper JSON 映射。测试可以注入别的实现
     */
    public McpSyncServer start(InputStream in, OutputStream out, McpJsonMapper jsonMapper) {
        var transport = new StdioServerTransportProvider(jsonMapper, in, out);
        // 不主动 initialize —— 握手由客户端发起。SDK 的 stdio provider 在
        // build() 里已经注册好 session factory，收到客户端的 initialize
        // 请求时自动完成能力协商。
        return McpServer.sync(transport)
                .serverInfo("cairn", "0.1.0")
                .instructions(instructions())
                .tools(toolSpecs(jsonMapper))
                .build();
    }

    /**
     * 把同一套工具挂到 Streamable HTTP 传输上（{@code /mcp}，单端点 POST/GET/DELETE）。
     *
     * @param transport 已配置好 contextExtractor 的 SDK servlet 传输
     */
    public McpSyncServer start(McpStreamableServerTransportProvider transport) {
        return McpServer.sync(transport)
                .serverInfo("cairn", "0.1.0")
                .instructions(instructions())
                .tools(toolSpecs(CairnMcpJson.mapper()))
                .build();
    }

    /**
     * 把同一套工具挂到旧版 HTTP+SSE 传输上（{@code /sse} + 消息端点）。
     */
    public McpSyncServer start(McpServerTransportProvider transport) {
        return McpServer.sync(transport)
                .serverInfo("cairn", "0.1.0")
                .instructions(instructions())
                .tools(toolSpecs(CairnMcpJson.mapper()))
                .build();
    }

    // ────────────────────────────────────────────────────────
    // 工具定义
    // ────────────────────────────────────────────────────────

    private List<McpServerFeatures.SyncToolSpecification> toolSpecs(McpJsonMapper jsonMapper) {
        List<McpServerFeatures.SyncToolSpecification> specs = new ArrayList<>();

        specs.add(tool(jsonMapper, "list_metrics",
                "列出当前语义层里可用的指标。"
                        + "返回每个指标的业务含义、所属数据集、是否可以跨粒度合并。"
                        + "forbidden=true 表示当前身份无权使用。",
                objectSchema(Map.of(), List.of()),
                (exchange, req) -> ok(jsonMapper,
                        Map.of("metrics", tools().listMetrics(principal(exchange))))));

        specs.add(tool(jsonMapper, "describe_metric",
                "一个指标的完整说明：表达式、口径、所属表，"
                        + "以及**能安全组合的维度**和**不能用的维度及其原因**。"
                        + "回答用户「这个指标怎么算的」「能不能按某维度拆」时用。",
                objectSchema(Map.of(
                        "metric", Map.of("type", "string",
                                "description", "指标名。先用 list_metrics 查")),
                        List.of("metric")),
                (exchange, req) -> {
                    String metric = str(req.arguments(), "metric");
                    if (metric == null || metric.isBlank()) {
                        return err(jsonMapper, "缺少参数 metric");
                    }
                    try {
                        return ok(jsonMapper,
                                tools().describeMetric(metric, principal(exchange)));
                    } catch (IllegalArgumentException e) {
                        return err(jsonMapper, e.getMessage());
                    }
                }));

        specs.add(tool(jsonMapper, "get_dimensions",
                "某个指标能**安全**组合的维度名。"
                        + "这里不含会 fan-out、会泄露或被策略拒绝的维度 —— "
                        + "直接用返回的维度做 groupBy 一定能编译通过。",
                objectSchema(Map.of(
                        "metric", Map.of("type", "string", "description", "指标名")),
                        List.of("metric")),
                (exchange, req) -> {
                    String metric = str(req.arguments(), "metric");
                    if (metric == null || metric.isBlank()) {
                        return err(jsonMapper, "缺少参数 metric");
                    }
                    try {
                        var scan = tools().dimensionDetails(metric, principal(exchange));
                        // 只给安全的 —— 这是 get_dimensions 的承诺。
                        // 但带上 required/reason：agent 不必先撞一次拒绝才知道
                        // 哪个维度是必须的。
                        var dims = new java.util.ArrayList<java.util.Map<String, Object>>();
                        for (var d : scan.safe()) {
                            var o = new java.util.LinkedHashMap<String, Object>();
                            o.put("name", d.name());
                            o.put("required", d.required());
                            if (d.required()) {
                                o.put("requiredReason", d.requiredReason());
                            }
                            if (d.isTime()) {
                                o.put("isTime", true);
                            }
                            dims.add(o);
                        }
                        return ok(jsonMapper, Map.of(
                                "metric", metric, "dimensions", dims));
                    } catch (IllegalArgumentException e) {
                        return err(jsonMapper, e.getMessage());
                    }
                }));

        specs.add(tool(jsonMapper, "query_metrics",
                "执行一次指标查询。成功返回数据（或只看 SQL），"
                        + "被拒绝时返回 reason / explain / suggestion / alternatives，"
                        + "可直接按 alternatives 重试。**不接受任意 SQL** —— "
                        + "只有指标 + 维度 + 筛选，这是保证正确性的前提。",
                objectSchema(Map.of(
                        "metrics", Map.of("type", "array",
                                "items", Map.of("type", "string"),
                                "description", "指标名数组"),
                        "groupBy", Map.of("type", "array",
                                "items", Map.of("type", "string"),
                                "description", "维度名数组，如 [\"orders.region\"]"),
                        "filters", Map.of("type", "array",
                                "description", "筛选条件数组。每项 {field, operator, value}。"
                                        + "operator 可用 EQ NE GT GTE LT LTE IN NOT_IN IS_NULL STARTS_WITH，"
                                        + "以及层级筛选 IN_SUBTREE / IN_ANCESTORS —— "
                                        + "那两个要多给一个 hierarchyConcept（如 \"Dept\"），"
                                        + "value 是起点；子树按模型里声明的父子关系展开，"
                                        + "不需要你知道是哪两列",
                                "items", Map.of("type", "object")),
                        "grain", Map.of("type", "string",
                                "description", "day / month / year，默认 day"),
                        "timeRange", Map.of("type", "object",
                                "description", "时间范围 {field, from, to}，半开区间 [from, to)；"
                                        + "field 必须是时间维度（dimension.is_time），from/to 写 "
                                        + "YYYY-MM-DD 或 YYYY-MM-DDTHH:mm[:ss]，两端至少给一个"),
                        "orderBy", Map.of("type", "array",
                                "description", "排序数组，每项 {field, direction}（asc/desc）。"
                                        + "field 只能是本次查询的指标名或 groupBy 里的维度引用",
                                "items", Map.of("type", "object",
                                        "properties", Map.of(
                                                "field", Map.of("type", "string"),
                                                "direction", Map.of("type", "string",
                                                        "description", "asc（默认）或 desc")))),
                        "limit", Map.of("type", "integer",
                                "description", "行数上限")),
                        List.of("metrics")),
                (exchange, req) -> {
                    try {
                        var result = tools().queryMetrics(
                            strList(req.arguments(), "metrics"),
                            strList(req.arguments(), "groupBy"),
                            filterList(req.arguments(), "filters"),
                            str(req.arguments(), "grain"),
                            timeRangeArg(req.arguments()),
                            orderByList(req.arguments(), "orderBy"),
                            intOrNull(req.arguments(), "limit"),
                            principal(exchange));
                        return render(jsonMapper, result);
                    } catch (IllegalArgumentException e) {
                        return err(jsonMapper, e.getMessage());
                    }
                }));

        specs.add(tool(jsonMapper, "lineage",
                "一个指标的来源：它读了哪些物理表、语义 dataset、字段。"
                        + "回答「这个数字怎么算出来的」「它读的是哪张表」。",
                objectSchema(Map.of(
                        "metric", Map.of("type", "string", "description", "指标名")),
                        List.of("metric")),
                (exchange, req) -> {
                    String m = str(req.arguments(), "metric");
                    if (m == null || m.isBlank()) {
                        return err(jsonMapper, "缺少参数 metric");
                    }
                    return render(jsonMapper, tools().lineage(m));
                }));

        specs.add(tool(jsonMapper, "field_impact",
                "反过来问：改一个字段会影响谁。返回受影响的指标，"
                        + "以及这个字段用在哪些关系里 —— "
                        + "只用于 join 的字段（如外键）不影响指标值，但会让 join 条件变。"
                        + "回答「我要改这一列，要回归哪些指标」时用它。",
                objectSchema(Map.of(
                        "field", Map.of("type", "string",
                                "description", "dataset.field，如 orders.amount")),
                        List.of("field")),
                (exchange, req) -> {
                    String f = str(req.arguments(), "field");
                    if (f == null || f.isBlank()) {
                        return err(jsonMapper, "缺少参数 field");
                    }
                    return render(jsonMapper, tools().fieldImpact(f));
                }));

        specs.add(tool(jsonMapper, "join_paths",
                "两张表之间的所有 join 路径，以及**每一步会不会放大行数**。"
                        + "回答「从 A 汇总到 B 该怎么走」「有几条路径」「哪条安全」。"
                        + "provenSafe=true 的路径可以在任何聚合下安全使用；"
                        + "没有安全路径时说明必须分开查。",
                objectSchema(Map.of(
                        "from", Map.of("type", "string",
                                "description", "起点 dataset 名"),
                        "to", Map.of("type", "string",
                                "description", "终点 dataset 名")),
                        List.of("from", "to")),
                (exchange, req) -> {
                    String from = str(req.arguments(), "from");
                    String to = str(req.arguments(), "to");
                    if (from == null || from.isBlank() || to == null || to.isBlank()) {
                        return err(jsonMapper, "需要 from 与 to 两个 dataset 名");
                    }
                    return render(jsonMapper, tools().joinPaths(from, to));
                }));

        specs.add(tool(jsonMapper, "rejection_stats",
                "最近 N 天被拒绝的查询按原因聚合：每条原因有多少次、该由谁修"
                        + "（AGENT 自己能改 / MODEL_AUTHOR 改模型 / ADMIN 给权限）、"
                        + "怎么修、以及模型体检里对应的受影响关系名。"
                        + "用来回答「模型该改哪里」「为什么大家总被拒」。",
                objectSchema(Map.of(
                        "days", Map.of("type", "integer",
                                "description", "时间窗（天），默认 7，限制 1..365")),
                        List.of()),
                (exchange, req) -> {
                    try {
                        Integer days = intOrNull(req.arguments(), "days");
                        return render(jsonMapper, tools().rejectionStats(days));
                    } catch (IllegalArgumentException e) {
                        return err(jsonMapper, e.getMessage());
                    }
                }));

        specs.add(tool(jsonMapper, "explain_rejection",
                "解释一次查询为什么会被拒绝。参数与 query_metrics 相同 —— "
                        + "把失败的那次原样传进来。返回原因、可操作的修复建议，"
                        + "以及能直接重试的替代方案。",
                objectSchema(Map.of(
                        "metrics", Map.of("type", "array",
                                "items", Map.of("type", "string")),
                        "groupBy", Map.of("type", "array",
                                "items", Map.of("type", "string")),
                        "filters", Map.of("type", "array",
                                "items", Map.of("type", "object")),
                        "grain", Map.of("type", "string"),
                        "timeRange", Map.of("type", "object"),
                        "orderBy", Map.of("type", "array",
                                "items", Map.of("type", "object"))),
                        List.of("metrics")),
                (exchange, req) -> {
                    try {
                        var result = tools().explainRejection(
                                strList(req.arguments(), "metrics"),
                                strList(req.arguments(), "groupBy"),
                                filterList(req.arguments(), "filters"),
                                str(req.arguments(), "grain"),
                                timeRangeArg(req.arguments()),
                                orderByList(req.arguments(), "orderBy"),
                                principal(exchange));
                        return render(jsonMapper, result);
                    } catch (IllegalArgumentException e) {
                        return err(jsonMapper, e.getMessage());
                    }
                }));

        return specs;
    }

    private static McpServerFeatures.SyncToolSpecification tool(
            McpJsonMapper jsonMapper,
            String name, String description, McpSchema.JsonSchema schema,
            BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest,
                    McpSchema.CallToolResult> handler) {
        // annotations 全部只读：9 个工具不会改动模型、策略、数据源或业务库
        // （query_metrics 只执行编译后的 SELECT / 只读方言 SQL）。
        // readOnlyHint=true 让 MCP 客户端（如 agentscope 的 McpClientManager）
        // 把工具判为只读、不经人工确认即可调用；缺省时部分客户端默认按「需确认」处理。
        McpSchema.Tool tool = McpSchema.Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(schema)
                .annotations(new McpSchema.ToolAnnotations(
                        null, true, false, true, false, null))
                .build();
        // 工具级错误必须是 CallToolResult(isError=true)，不是 JSON-RPC 错误：
        // 后者会让客户端认为整条连接/协议有问题，而「模型没发布」「参数不对」
        // 是工具层面的正常失败，连接应该继续可用。
        BiFunction<McpSyncServerExchange, McpSchema.CallToolRequest,
                McpSchema.CallToolResult> guarded = (exchange, req) -> {
            try {
                return handler.apply(exchange, req);
            } catch (IllegalArgumentException | IllegalStateException e) {
                return err(jsonMapper, e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage());
            } catch (RuntimeException e) {
                return err(jsonMapper, "工具执行失败：" + e.getClass().getSimpleName());
            }
        };
        return new McpServerFeatures.SyncToolSpecification(tool, null, guarded);
    }

    /** 构造一个简单的 object schema。 */
    private static McpSchema.JsonSchema objectSchema(Map<String, Object> properties,
                                                     List<String> required) {
        // additionalProperties=false：未知参数一律拒绝，而不是静默忽略。
        // 静默忽略的表现是「传了筛选但没生效」，用户拿到全量数据还以为筛过了 ——
        // 这与 HTTP 端点「未知键 400」是同一条原则。
        return new McpSchema.JsonSchema("object", properties, required,
                false, null, null);
    }

    // ────────────────────────────────────────────────────────
    // 结果渲染
    // ────────────────────────────────────────────────────────

    private static McpSchema.CallToolResult ok(McpJsonMapper jsonMapper, Object payload) {
        return render(jsonMapper, payload);
    }

    /**
     * 把结果渲染成 MCP 的 CallToolResult。
     *
     * <p>既写 text content（给大多数客户端的模型看），也写 structuredContent
     * （给支持结构化结果的客户端）。两处内容一致 —— 不一致会让两个客户端
     * 看到不同的答案，那是最难查的一类 bug。
     */
    private static McpSchema.CallToolResult render(McpJsonMapper jsonMapper, Object payload) {
        String json;
        try {
            json = jsonMapper.writeValueAsString(payload);
        } catch (IOException e) {
            return McpSchema.CallToolResult.builder()
                    .addTextContent("序列化结果失败：" + e.getMessage())
                    .isError(true)
                    .build();
        }
        Map<String, Object> structured;
        try {
            structured = jsonMapper.readValue(json, new TypeRef<Map<String, Object>>() {
            });
        } catch (IOException e) {
            // 刚序列化出来的 JSON 读不回去，说明映射实现不一致。只用文本返回，
            // 不因为结构化字段失败就丢掉整个结果。
            return McpSchema.CallToolResult.builder()
                    .addTextContent(json)
                    .isError(false)
                    .build();
        }
        return McpSchema.CallToolResult.builder()
                .addTextContent(json)
                .structuredContent(structured)
                .isError(false)
                .build();
    }

    private static McpSchema.CallToolResult err(McpJsonMapper jsonMapper, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "error");
        body.put("message", message);
        String json;
        try {
            json = jsonMapper.writeValueAsString(body);
        } catch (IOException e) {
            json = "{\"status\":\"error\"}";
        }
        return McpSchema.CallToolResult.builder()
                .addTextContent(json)
                .isError(true)
                .build();
    }

    // ────────────────────────────────────────────────────────
    // 参数解析
    // ────────────────────────────────────────────────────────

    /**
     * 身份。stdio 客户端是本地可信方，默认匿名；HTTP/SSE 的身份来自
     * 传输层 contextExtractor 放入的 {@link McpTransportContext}。
     *
     * <p>**不从参数解析身份** —— 工具参数是 agent 写的，能被伪造。
     */
    private com.liusongbo.cairn.spec.auth.Principal principal(McpSyncServerExchange exchange) {
        McpTransportContext ctx;
        try {
            ctx = exchange.transportContext();
        } catch (RuntimeException e) {
            ctx = McpTransportContext.EMPTY;
        }
        Object direct = ctx == null ? null : ctx.get(PRINCIPAL_KEY);
        if (direct instanceof com.liusongbo.cairn.spec.auth.Principal p) {
            return p;
        }
        return principalResolver.resolve(ctx == null ? McpTransportContext.EMPTY : ctx);
    }

    private static String str(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        return v == null ? null : String.valueOf(v);
    }

    private static Integer intOrNull(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + key + " 不是整数：" + v);
        }
    }

    private static List<String> strList(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                out.add(String.valueOf(o));
            }
            return out;
        }
        throw new IllegalArgumentException("参数 " + key + " 应为数组");
    }

    /** 解析 timeRange 参数为 Map；类型不对时抛 IllegalArgumentException。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> timeRangeArg(Map<String, Object> args) {
        Object v = args == null ? null : args.get("timeRange");
        if (v == null) {
            return null;
        }
        if (v instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException("参数 timeRange 应为对象 {field, from, to}");
    }

    /** 解析 orderBy 参数为对象数组。 */
    private static List<Map<String, Object>> orderByList(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map)) {
                    throw new IllegalArgumentException("orderBy 的每一项都应是对象 {field, direction}");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) o;
                out.add(m);
            }
            return out;
        }
        throw new IllegalArgumentException("参数 orderBy 应为数组");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filterList(Map<String, Object> args, String key) {
        Object v = args == null ? null : args.get(key);
        if (v == null) {
            return List.of();
        }
        if (v instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map)) {
                    throw new IllegalArgumentException("filters 的每一项都应是对象");
                }
                out.add((Map<String, Object>) o);
            }
            return out;
        }
        throw new IllegalArgumentException("参数 filters 应为数组");
    }

    private static String instructions() {
        return """
                这是 Cairn 语义层。它只回答能被证明正确的查询。

                使用顺序：
                1. list_metrics —— 先看有哪些指标
                2. get_dimensions —— 拿到这个指标**安全**的维度（不要自己猜维度名）
                3. query_metrics —— 执行

                被拒绝是正常结果，不是故障。返回里的 reason 是可分支的枚举，
                explain 是人能读的原因，suggestion 是怎么改，
                alternatives 是可以直接重试的参数组合。
                不确定为什么被拒时用 explain_rejection。

                query_metrics 不接受任意 SQL —— 只有指标 + 维度 + 筛选。
                这是保证「不给错误数字」的前提。
                """;
    }
}
