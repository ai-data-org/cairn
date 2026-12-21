package com.liusongbo.cairn.spec.ir;

import com.liusongbo.cairn.spec.model.ClosureTable;
import com.liusongbo.cairn.spec.model.Field;
import com.liusongbo.cairn.spec.model.Relationship;
import com.liusongbo.cairn.spec.model.SemanticModel;

import java.util.Optional;

/**
 * 一次层级筛选的绑定结果：在哪张表上、用哪两列、往哪个方向走。
 *
 * <h2>为什么绑定要单独成一个类型</h2>
 *
 * <p>「技术体系下面所有部门」这句话里有三件事，它们的来源不同：
 *
 * <ul>
 *   <li><b>概念名</b> —— 用户说的。{@code Dept}</li>
 *   <li><b>起点值</b> —— 用户说的。{@code d2}</li>
 *   <li><b>哪两列是父子、哪张表装着它们</b> —— 模型作者说的。用户不知道也不需要知道</li>
 * </ul>
 *
 * <p>前两件在 {@link Filter.Value.Hierarchy} 里，第三件只能从模型查。
 * 把「查到的第三件」显式成一个值，而不是让渲染器边拼 SQL 边查：
 * 校验在编译早期一次做完，渲染阶段就只剩拼字符串 —— 那里的分支越少，
 * 「生成了语法合法但语义错的 SQL」的机会越少。
 *
 * <h2>方向</h2>
 *
 * <p>{@link Direction#SUBTREE} 是往下（这个值以及它下面所有的），
 * {@link Direction#ANCESTORS} 是往上（这个值以及它的所有上级）。
 * 两个方向用的是同一对列，只是递归项里的连接方向相反。
 */
public record HierarchyBinding(
        /** 关系名。诊断与审计里用得上 —— 用户要去模型里改它。 */
        String relationship,
        /** 物理来源，如 {@code dw.dim_depts}。已含库前缀，可直接进 FROM。 */
        String table,
        /** 节点自己的标识列（父指针指向的那一列）。 */
        String keyColumn,
        /** 指向上级的那一列。为 null 表示根节点（自关联里的 NULL parent）。 */
        String parentColumn,
        Direction direction,
        /** 起点值。数值或文本，按原类型绑定。 */
        Filter.Value seed,
        /** keyColumn 的逻辑类型，用于在绑定期发现「拿数字筛文本」这类错配。 */
        Field.LogicalType keyType,
        /**
         * 预先展开的闭包表。非空时**不生成递归 CTE**，改查这张表。
         *
         * <p>这样方言不支持递归（Doris）时也能用层级筛选 —— 代价是
         * 要有人负责建表与刷新，见 {@link com.liusongbo.cairn.spec.model.ClosureTable}。
         */
        ClosureTable closure
) {

    /** 往下还是往上。 */
    public enum Direction {
        /** 这个值，以及它下面所有的后代。 */
        SUBTREE,
        /** 这个值，以及它所有的祖先。 */
        ANCESTORS
    }

    public HierarchyBinding {
        if (relationship == null || relationship.isBlank()) {
            throw new IllegalArgumentException("层级绑定缺关系名");
        }
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("层级关系「" + relationship + "」没有物理来源");
        }
        if (keyColumn == null || keyColumn.isBlank()) {
            throw new IllegalArgumentException("层级关系「" + relationship + "」缺标识列");
        }
        if (direction == null || seed == null) {
            throw new IllegalArgumentException("层级绑定缺方向或起点");
        }
        keyType = keyType == null ? Field.LogicalType.UNKNOWN : keyType;
    }

    /** 这次筛选能不能不用递归。 */
    public boolean usesClosure() {
        return closure != null;
    }

    /**
     * 从模型里找出一次层级筛选的绑定。
     *
     * @param model 语义模型
     * @param value 用户写的层级值（概念 + 起点）
     * @return 找不到时为空 —— 调用方据此拒绝，**不要当成「不展开」**。
     *         不展开意味着筛一个具体值，那是另一个意思（{@link Filter.Operator#EQ}）
     */
    public static Optional<HierarchyBinding> resolve(SemanticModel model,
                                                     Filter.Value.Hierarchy value) {
        // 不带方向时按「往下」解。这个重载只给「这棵树大致长什么样」这类
        // 展示用途；编译路径一律用带 operator 的那一个，方向才不会被默认值悄悄定死。
        return resolve(model, value, Direction.SUBTREE, null);
    }

    /**
     * 同上，但带方向与用于类型核对的外层字段。
     *
     * @param operator 只有 {@code IN_SUBTREE} / {@code IN_ANCESTORS} 有意义，其它返回空
     * @param fieldRef 外层字段引用（如 {@code fact.dept_id}），用于类型核对；可为 null
     */
    public static Optional<HierarchyBinding> resolve(SemanticModel model,
                                                     Filter.Value.Hierarchy value,
                                                     String operator,
                                                     String fieldRef) {
        Direction dir = switch (operator == null ? "" : operator) {
            case "IN_SUBTREE" -> Direction.SUBTREE;
            case "IN_ANCESTORS" -> Direction.ANCESTORS;
            default -> null;
        };
        if (dir == null) {
            return Optional.empty();
        }
        return resolve(model, value, dir, fieldRef);
    }

    private static Optional<HierarchyBinding> resolve(SemanticModel model,
                                                      Filter.Value.Hierarchy value,
                                                      Direction dir,
                                                      String fieldRef) {
        Relationship rel = model.hierarchyOf(value.concept());
        if (rel == null) {
            return Optional.empty();
        }
        var dataset = model.dataset(rel.to()).orElse(null);
        if (dataset == null) {
            return Optional.empty();
        }
        Field keyField = dataset.field(rel.toFields().get(0));
        Field parentField = dataset.field(rel.fromFields().get(0));
        if (keyField == null || parentField == null) {
            // 构造校验已经保证了它们存在；这里是防御，返回空让调用方拒绝
            return Optional.empty();
        }
        Field.LogicalType keyType = keyField.datatype();
        if (fieldRef != null) {
            // 外层字段与节点标识列做比较。类型对不上时数据库会做隐式转换，
            // 而隐式转换的方向取决于库 —— MySQL 会把两边都转成数字，
            // 'd2' 于是变成 0，结果是「一行都匹配不上」。那看起来像「这棵树是空的」，
            // 而不是「你筛错了类型」。所以这里用一个更明确的信号：
            // 以**外层字段**的类型为准（它就是被比较的那一边）。
            var lookup = model.lookupField(fieldRef);
            if (lookup instanceof SemanticModel.FieldLookup.Found found) {
                keyType = found.field().datatype();
            }
        }
        return Optional.of(new HierarchyBinding(
                rel.name(),
                dataset.source(),
                rel.toFields().get(0),
                rel.fromFields().get(0),
                dir,
                value.seed(),
                keyType,
                rel.closure()));
    }
}
