package com.cairn.runtime.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 配置台 handler 的请求抽象。
 *
 * <h2>为什么需要这一层</h2>
 *
 * <p>{@link ModelAdminServer} 里有 50 个 handler，每个都是
 * 「读 query / 读 body → 调业务 → 写响应」。这 50 个方法体是
 * 四年迭代里被真实问题磨出来的（见各方法的注释），不该因为换 Web 框架
 * 就推倒重写。
 *
 * <p>所以要换掉的只是**最外面那层 HTTP 交换对象**：从 JDK 的
 * {@code HttpExchange} 换成一个只表达「这次请求要什么」的接口。
 * 业务代码一行不动，框架可以换。
 *
 * <h2>为什么不是直接用 HttpServletRequest</h2>
 *
 * <p>那会把 Spring 的 API 泄漏到 50 个业务方法里，将来想再换外壳
 * （比如加一个 gRPC 入口）就得再改一遍。而且 {@code HttpServletRequest}
 * 的 body 只能读一次 —— 这个接口把「读 body」定义成一次性操作，
 * 与那一点吻合，但也让调用方明确知道不能读两次。
 */
public interface AdminRequest {

    /** 请求方法。大写，如 {@code GET} / {@code POST}。 */
    String method();

    /** 请求路径（不含 query string）。 */
    String path();

    /**
     * 读请求体。**只能读一次** —— 第二次调用返回空流。
     *
     * <p>这个约束来自 Servlet 与 JDK HttpServer 的共同行为。
     * 写成「可重复读」会诱使调用方读两次，而第二次拿到空内容时
     * 报错信息指向的是 JSON 解析失败，不是「你读了两遍」。
     */
    InputStream body() throws IOException;

    /** 取请求头。返回第一个值，没有则 null。大小写不敏感。 */
    String header(String name);

    /** 所有请求头的名字。 */
    List<String> headerNames();

    /** 原始 query string（不含 {@code ?}）。可能为 null。 */
    String query();

    /** 写响应。只调用一次。 */
    AdminResponse response();
}
