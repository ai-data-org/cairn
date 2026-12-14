package com.cairn.runtime.config;

import java.io.IOException;
import java.io.OutputStream;

/**
 * 配置台 handler 的响应抽象。
 *
 * <p>与 {@link AdminRequest} 成对：业务方法只管「状态码 + 一段字节」，
 * 由适配层决定怎么落到具体的 HTTP 实现上。
 */
public interface AdminResponse {

    /** 状态码。必须在 {@link #body()} 之前设定。 */
    void status(int code);

    /** 设置响应头。同名可多次调用（追加）。 */
    void header(String name, String value);

    /** 响应体输出流。只取一次，取到后即可写入并关闭。 */
    OutputStream body() throws IOException;
}
