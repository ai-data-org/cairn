package com.cairn.runtime.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/**
 * 成功响应的统一序列化入口。
 *
 * <p>与 {@link GlobalExceptionHandler} 同一个原因返回
 * {@code ResponseEntity<String>} 而不是直接返回 {@code Result}：
 * Spring Boot 4 的 web 层用 Jackson 3，而 Cairn 用 Jackson 2；
 * 把 Jackson 2 的封套交给 Jackson 3 序列化会得到类型元数据。
 * 这里自己序列化，绕开两代 Jackson 的边界。
 */
public final class JsonResponse {

    private static final ObjectWriter WRITER = new ObjectMapper().writer();

    private JsonResponse() {
    }

    /** 200 + {@code {code:200, message:"success", data}}。 */
    public static ResponseEntity<String> ok(Object data) {
        return of(200, Result.ok(data));
    }

    /** 201 + 同样形状的封套（封套内 code 仍是 200，与 chatdata-agent 一致）。 */
    public static ResponseEntity<String> created(Object data) {
        return of(201, Result.created(data));
    }

    /** 指定 HTTP 状态码与封套。 */
    public static ResponseEntity<String> of(int status, Result<?> body) {
        try {
            return ResponseEntity.status(HttpStatus.valueOf(status))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(WRITER.writeValueAsString(body.toMap()));
        } catch (JsonProcessingException e) {
            // 封套序列化失败几乎不可能（字段都是字符串/数字/Map），但万一
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":\"internal\",\"message\":\"响应序列化失败\"}");
        }
    }
}
