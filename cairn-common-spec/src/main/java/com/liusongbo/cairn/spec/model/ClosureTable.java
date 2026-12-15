package com.liusongbo.cairn.spec.model;

/**
 * 一张预先展开好的层级闭包表。
 *
 * <h2>它解决什么问题</h2>
 *
 * <p>层级筛选默认编译成递归 CTE。但有的库（实测 Doris 2.1.7）根本不支持
 * 递归查询 —— 没有 {@code WITH RECURSIVE}，自引用 CTE 也会报
 * {@code Unknown table}。在那样的库上，层级能力原本只能拒绝。
 *
 * <p>闭包表把「谁是谁的祖先」预先算好存成一张两列的表，查询时退化成
 * 一次普通子查询。于是**任何库都能用**，代价是要有人负责建表与刷新。
 *
 * <h2>契约</h2>
 *
 * <p>表里每一行 {@code (ancestor, descendant)} 表示「ancestor 是 descendant
 * 的祖先**或它自己**」。也就是说：
 *
 * <ul>
 *   <li>每个节点都必须有一行 {@code (n, n)} —— <b>自反行不能少</b>。
 *       少了它，筛一个叶子节点会得到空集，而那看起来像「这个部门下面没人」</li>
 *   <li>任意深度的祖孙关系都要有行。只存直接父子关系是不够的 ——
 *       那样查询就退化成查一层，而结果会小一整截，且不报错</li>
 * </ul>
 *
 * <p>这两条没法在编译期从 SQL 结构上看出来，所以发布时会拿真库探一次
 * （见 {@code ClosureTableCheck}）。探不出来（连不上库）就明说没验。
 *
 * <h2>与递归路径的关系</h2>
 *
 * <p>声明了闭包表就用它，**优先于递归** —— 即使方言支持递归。
 * 理由有两个：作者声明它通常是为了性能；而且它给了 MySQL / PG 上
 * 一条能跟递归结果对照的路径（差分测试正是这么验的）。
 *
 * @param table            物理来源，形如 {@code dw.dept_closure}。按原样加引号
 * @param ancestorColumn   祖先列。存的是层级标识列的取值
 * @param descendantColumn 后代列
 */
public record ClosureTable(
        String table,
        String ancestorColumn,
        String descendantColumn
) {

    /** 不给列名时的默认值。 */
    public static final String DEFAULT_ANCESTOR = "ancestor";
    public static final String DEFAULT_DESCENDANT = "descendant";

    public ClosureTable {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("闭包表缺物理来源（table）");
        }
        table = table.trim();
        ancestorColumn = blankToDefault(ancestorColumn, DEFAULT_ANCESTOR);
        descendantColumn = blankToDefault(descendantColumn, DEFAULT_DESCENDANT);
        if (ancestorColumn.equalsIgnoreCase(descendantColumn)) {
            // 两列同名会导致 `WHERE ancestor = ?` 与 `SELECT ancestor` 都指向同一列，
            // 展开结果永远是「只有种子自己」—— 一个看起来正常的错数字。
            throw new IllegalArgumentException(
                    "闭包表的祖先列与后代列不能是同一列：" + ancestorColumn);
        }
    }

    private static String blankToDefault(String v, String def) {
        return v == null || v.isBlank() ? def : v.trim();
    }

    /** 只给了表名，列名用默认的。 */
    public static ClosureTable of(String table) {
        return new ClosureTable(table, null, null);
    }
}
