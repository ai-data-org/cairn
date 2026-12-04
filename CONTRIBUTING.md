# 贡献

## 构建

需要 Java 21。

```bash
mvn -q test          # 全部测试
mvn -pl cairn-spec test  # 只测编译内核
```

覆盖率报告在 `*/target/site/jacoco/index.html`。

## 最重要的约定

**新增任何「拒绝」场景时，先写负向测试。**

ADR-0001 承诺「证明不了就不给数字」。这个承诺只靠测试守护 ——
一旦某次重构让一个拒绝悄悄变成「返回数字」，CI 必须立刻红。
参考 `cairn-spec/src/test/java/com/cairn/spec/plan/PathCardinalityTest.java`。

## 代码风格

- 类与方法上的注释解释**为什么**，不解释做了什么
- 值类型用 `record`，不可变
- 包结构：`ossie`（外部格式映射）/ `model`（内部语义）/ `ir`（查询中间表示）
  / `plan`（规划与判定）/ `emit`（方言渲染）
- 错误信息写给使用者看，不是写给编译器看
