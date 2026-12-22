package com.liusongbo.cairn.mcp;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP SDK 与 Cairn 共用的 Jackson 3 接线。
 *
 * <h2>为什么需要这个类</h2>
 *
 * <p>官方 MCP Java SDK 0.17.2 把 JSON 实现做成可插拔接口（默认通过
 * {@code ServiceLoader} 找绑定）。默认绑定是 Jackson 2（{@code mcp-json-jackson2}），
 * 而 Cairn 全栈用 Spring Boot 4 自带的 Jackson 3（{@code tools.jackson}）。
 * 让两套 Jackson 并存既增加依赖又容易在序列化行为上分叉。
 *
 * <p>所以 JSON 映射直接用 {@code mcp-json-jackson3} 的
 * {@link JacksonMcpJsonMapper}（它实现同一接口）。它走本类的 {@link JsonMapper}
 * 实例，与 Spring MVC 侧的 Jackson 3 配置对齐（项目没有自定义序列化器，默认即可）。
 */
public final class CairnMcpJson {

    /** 与 Spring MVC 等价的 Jackson 3 mapper：默认配置即可，无需特例。 */
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private CairnMcpJson() {
    }

    /** 给 SDK 的 JSON 映射（Transport 与协议消息编解码都用它）。 */
    public static McpJsonMapper mapper() {
        return new JacksonMcpJsonMapper(MAPPER);
    }
}
