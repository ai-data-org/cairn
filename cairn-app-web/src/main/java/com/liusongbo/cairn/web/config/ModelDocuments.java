package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.spec.model.SemanticModel;
import com.liusongbo.cairn.spec.ossie.OssieLoader;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 模型文档（Ossie YAML）的加载与校验。存草稿前调用，保证库里存的都能编译。 */
public final class ModelDocuments {

    private ModelDocuments() {
    }

    /**
     * 校验文档能否加载成模型。
     *
     * @throws IllegalArgumentException 加载失败，消息里带原因
     */
    public static SemanticModel validate(String doc) {
        try {
            return OssieLoader.load(
                    new ByteArrayInputStream(doc.getBytes(StandardCharsets.UTF_8)),
                    "<store>");
        } catch (OssieLoader.OssieLoadException e) {
            throw new IllegalArgumentException("模型无法加载：" + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalArgumentException("模型无法加载：" + e.getMessage(), e);
        }
    }
}
