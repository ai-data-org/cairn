package com.liusongbo.cairn.web.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.liusongbo.cairn.web.entity.CairnComment;
import com.liusongbo.cairn.web.mapper.CairnCommentMapper;

import java.time.Instant;
import java.util.List;

/**
 * 协作评论的 MyBatis-Plus 持久化（替代原 {@code CommentStore}）。
 * 追加式，没有编辑与删除。
 */
public class CairnCommentRepository {

    private static final int MAX_BODY = 4000;
    private static final int MAX_AUTHOR = 128;

    private final CairnCommentMapper mapper;

    public CairnCommentRepository(CairnCommentMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 评论对象。三种前缀：
     * <ul>
     *   <li>{@code model:<name>} —— 整个模型</li>
     *   <li>{@code metric:<model>.<metric>} —— 某个指标</li>
     *   <li>{@code version:<id>} —— 某个版本</li>
     * </ul>
     */
    public record Subject(Type type, String model, String metric, Long versionId) {

        public enum Type { MODEL, METRIC, VERSION }

        /** 严格解析：拼错的主体串必须拒绝，不能尽力而为。 */
        public static Subject parse(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("评论对象不能为空");
            }
            String s = raw.trim();
            int colon = s.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException(
                        "评论对象格式不对：应为 model:<名> / metric:<模型>.<指标> / version:<id>");
            }
            String kind = s.substring(0, colon);
            String rest = s.substring(colon + 1);
            if (rest.isBlank()) {
                throw new IllegalArgumentException("评论对象缺少名字：" + s);
            }
            return switch (kind) {
                case "model" -> new Subject(Type.MODEL, rest, null, null);
                case "metric" -> {
                    // 按第一个点切：模型名是标识符不含点，指标名里可能有
                    int dot = rest.indexOf('.');
                    if (dot <= 0 || dot == rest.length() - 1) {
                        throw new IllegalArgumentException(
                                "指标评论对象应为 metric:<模型>.<指标>，收到：" + s);
                    }
                    yield new Subject(Type.METRIC, rest.substring(0, dot),
                            rest.substring(dot + 1), null);
                }
                case "version" -> {
                    long id;
                    try {
                        id = Long.parseLong(rest);
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException("版本 id 不是数字：" + rest);
                    }
                    yield new Subject(Type.VERSION, null, null, id);
                }
                default -> throw new IllegalArgumentException(
                        "未知的评论对象类型：" + kind + "（只支持 model / metric / version）");
            };
        }

        public String serialize() {
            return switch (type) {
                case MODEL -> "model:" + model;
                case METRIC -> "metric:" + model + "." + metric;
                case VERSION -> "version:" + versionId;
            };
        }
    }

    /** 追加一条，返回落库后的记录。 */
    public CairnComment add(String rawSubject, String body, String author) {
        Subject subject = Subject.parse(rawSubject);
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("评论内容不能为空");
        }
        if (body.length() > MAX_BODY) {
            throw new IllegalArgumentException(
                    "评论太长（" + body.length() + " 字，上限 " + MAX_BODY + "）。"
                            + "长文请写进模型说明或目标文档。");
        }
        String who = author == null || author.isBlank() ? "anonymous" : author.trim();
        if (who.length() > MAX_AUTHOR) {
            throw new IllegalArgumentException("作者名太长");
        }
        CairnComment row = new CairnComment();
        row.setSubject(subject.serialize());
        row.setBody(body);
        row.setAuthor(who);
        row.setCreatedAt(Instant.now());
        mapper.insert(row);
        return mapper.selectById(row.getId());
    }

    /** 某个主体下的评论，按时间正序（最早的在上面，像对话）。 */
    public List<CairnComment> list(String rawSubject) {
        Subject subject = Subject.parse(rawSubject);
        return mapper.selectList(new LambdaQueryWrapper<CairnComment>()
                .eq(CairnComment::getSubject, subject.serialize())
                .orderByAsc(CairnComment::getCreatedAt)
                .orderByAsc(CairnComment::getId));
    }

    /**
     * 某个模型下的全部评论 —— 含模型本身、它的指标、它的版本。
     * 模型名可能含 {@code _}，先按前缀查再在内存里精确过滤，避免 LIKE 通配符误匹配。
     */
    public List<CairnComment> forModel(String modelName) {
        String modelSubject = "model:" + modelName;
        String metricPrefix = "metric:" + modelName + ".";
        return mapper.selectList(new LambdaQueryWrapper<CairnComment>()
                        .and(w -> w.eq(CairnComment::getSubject, modelSubject)
                                .or().likeRight(CairnComment::getSubject, "metric:" + modelName))
                        .orderByAsc(CairnComment::getCreatedAt)
                        .orderByAsc(CairnComment::getId))
                .stream()
                .filter(c -> modelSubject.equals(c.getSubject())
                        || (c.getSubject() != null && c.getSubject().startsWith(metricPrefix)))
                .toList();
    }
}
