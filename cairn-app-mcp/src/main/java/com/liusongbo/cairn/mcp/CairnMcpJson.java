package com.liusongbo.cairn.mcp;

import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MCP SDK 与 Cairn 共用的 Jackson 3 接线。
 *
 * <h2>为什么需要这个类</h2>
 *
 * <p>官方 MCP Java SDK 0.17.2 把 JSON 实现做成两个可插拔接口：
 * {@link McpJsonMapper} 与 {@link JsonSchemaValidator}，默认通过
 * {@code ServiceLoader} 找绑定。默认绑定是 Jackson 2（{@code mcp-json-jackson2}），
 * 而 Cairn 全栈用 Spring Boot 4 自带的 Jackson 3（{@code tools.jackson}）。
 * 让两套 Jackson 并存既增加依赖又容易在序列化行为上分叉。
 *
 * <p>所以：
 * <ul>
 *   <li>JSON 映射直接用 {@code mcp-json-jackson3} 的
 *       {@link JacksonMcpJsonMapper}（它实现同一接口）；</li>
 *   <li>schema 校验同理，用 networknt 的 Jackson 3 版 {@code SchemaRegistry}，
 *       适配成 0.17.2 的 {@link JsonSchemaValidator} 接口。</li>
 * </ul>
 *
 * <p>两者都走同一个 {@link JsonMapper} 实例，与 Spring MVC 侧的 Jackson 3
 * 配置对齐（项目没有自定义序列化器，默认即可）。
 */
final class CairnMcpJson {

    /** 与 Spring MVC 等价的 Jackson 3 mapper：默认配置即可，无需特例。 */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private CairnMcpJson() {
    }

    /** 给 SDK 的 JSON 映射（Transport 与协议消息编解码都用它）。 */
    static McpJsonMapper mapper() {
        return new JacksonMcpJsonMapper(MAPPER);
    }

    /**
     * 给 SDK 的 schema 校验器。
     *
     * <p>SDK 只会在工具声明了 {@code outputSchema} 时才调用它；
     * Cairn 的工具没声明输出 schema，所以实际调用路径很少走到这里。
     * 但 SDK 会在 build 阶段要求它非空，所以仍然要实现完整。
     */
    static JsonSchemaValidator validator() {
        return new NetworkntValidator(MAPPER);
    }

    /**
     * 用 networknt json-schema-validator 3.x（Jackson 3 版）实现
     * 0.17.2 的 {@link JsonSchemaValidator}。
     */
    private static final class NetworkntValidator implements JsonSchemaValidator {

        private final JsonMapper jsonMapper;
        private final SchemaRegistry registry = SchemaRegistry.withDefaultDialect(
                com.networknt.schema.SpecificationVersion.DRAFT_2020_12);
        private final Map<String, Schema> cache = new ConcurrentHashMap<>();

        NetworkntValidator(JsonMapper jsonMapper) {
            this.jsonMapper = jsonMapper;
        }

        @Override
        public ValidationResponse validate(Map<String, Object> schema,
                                           Object json) {
            try {
                String schemaKey = jsonMapper.writeValueAsString(schema);
                Schema compiled = cache.computeIfAbsent(schemaKey, k -> {
                    JsonNode node = jsonMapper.readTree(k);
                    return registry.getSchema(node);
                });
                JsonNode payload = jsonMapper.valueToTree(json);
                List<com.networknt.schema.Error> errors = compiled.validate(payload);
                if (errors.isEmpty()) {
                    return ValidationResponse.asValid(jsonMapper.writeValueAsString(payload));
                }
                String joined = errors.stream()
                        .map(e -> e.getMessage())
                        .reduce((a, b) -> a + "; " + b)
                        .orElse("schema validation failed");
                return ValidationResponse.asInvalid(joined);
            } catch (RuntimeException e) {
                return ValidationResponse.asInvalid("schema 校验异常：" + e.getMessage());
            }
        }
    }
}
