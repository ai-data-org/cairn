package com.liusongbo.cairn.web.controller;

import com.liusongbo.cairn.web.http.Result;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.liusongbo.cairn.web.http.GlobalExceptionHandler;

@DisplayName("ConsoleController 静态资源")
class ConsoleControllerTest {

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(new ConsoleController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("/console 重定向到 /console/")
    void rootRedirects() throws Exception {
        mvc.perform(get("/console"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "/console/"));
    }

    @Test
    @DisplayName("/console/ 有产物时返回 index.html，没产物时返回 503 no_console")
    void consoleRoot() throws Exception {
        MvcResult r = mvc.perform(get("/console/")).andReturn();
        int status = r.getResponse().getStatus();
        if (status == 200) {
            assertThat(r.getResponse().getContentType()).startsWith("text/html");
        } else {
            assertThat(status).isEqualTo(503);
            assertThat(r.getResponse().getContentAsString()).contains("no_console");
        }
    }

    @Test
    @DisplayName("前端已构建时，带扩展名但找不到的资源返回 404 not_found")
    void missingAssetReturns404() throws Exception {
        // 前端产物不在版本库里（.gitignore）。没有产物时任何 /console/** 都应是
        // 503 no_console；有产物时缺失的带扩展名资源才是 404。
        boolean built = ConsoleControllerTest.class.getResource("/console/index.html") != null;
        if (built) {
            mvc.perform(get("/console/assets/nope.js"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("not_found"));
        } else {
            mvc.perform(get("/console/assets/nope.js"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("no_console"));
        }
    }
}
