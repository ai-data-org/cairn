package com.liusongbo.cairn.web.config;

import com.liusongbo.cairn.ontology.OssieOntologyDocument;
import com.liusongbo.cairn.ontology.Ontology;

/** 本体文档（Ossie YAML）的解析与校验。本体不能有环。 */
public final class OntologyDocuments {

    private OntologyDocuments() {
    }

    /**
     * 校验文档能否加载成本体。
     *
     * @throws IllegalArgumentException 加载失败，消息里带原因
     */
    public static Ontology validate(String doc) {
        try {
            var mapper = tools.jackson.dataformat.yaml.YAMLMapper.builder()
                    .disable(tools.jackson.databind.DeserializationFeature
                            .FAIL_ON_UNKNOWN_PROPERTIES)
                    .build();
            OssieOntologyDocument parsed = mapper.readValue(doc, OssieOntologyDocument.class);
            return Ontology.of(parsed);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException(readableParseError(e), e);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    /**
     * 把 Jackson 的报错翻译成用户能看懂的话。
     *
     * <p>原始消息说的是 Java 类名（如「Cannot construct instance of
     * java.util.ArrayList」），而用户写的是 {@code extends: Dept} —— 应写成数组。
     * 这里按已知写错方式给出具体建议；认不出的保留原始消息。
     */
    static String readableParseError(tools.jackson.core.JacksonException e) {
        if (e instanceof tools.jackson.databind.exc.MismatchedInputException mie) {
            String path = mie.getPath().stream()
                    .map(r -> r.getPropertyName() != null
                            ? r.getPropertyName() : "[" + r.getIndex() + "]")
                    .collect(java.util.stream.Collectors.joining("."));
            String target = mie.getTargetType() == null
                    ? "" : mie.getTargetType().getSimpleName();
            if ("ArrayList".equals(target) || "List".equals(target)) {
                return "本体格式错误：`" + path + "` 应该是数组，"
                        + "写成 `key: [值]` 或在该行下方用 `- 值` 逐行列出。";
            }
            return "本体格式错误：`" + path + "` 的类型不对，"
                    + "期望 " + (target.isBlank() ? "另一种类型" : target) + "。";
        }
        String raw = e.getMessage() == null ? "" : e.getMessage().split("\n")[0];
        return "本体无法解析：" + raw
                + "。检查缩进（YAML 用空格不用 Tab）与字段名。";
    }

    /** 从库里的文档建一个可用的本体。 */
    public static Ontology toOntology(String doc) {
        return validate(doc);
    }
}
