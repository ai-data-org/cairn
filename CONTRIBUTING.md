# 贡献

欢迎提交 Issue 与 Pull Request。提交即表示你同意以 [Apache License 2.0](LICENSE)
许可你的贡献。

## 构建

需要 Java 21。

```bash
mvn verify               # 全部测试 + 覆盖率门禁（提交前跑这个）
mvn test                 # 只跑测试，不查覆盖率
mvn -pl cairn-common-spec test  # 只测编译内核
```

**`mvn test` 不会查覆盖率。** 门禁绑在 `verify` 阶段（ADR-0017），
所以提交前用 `mvn verify`。覆盖率报告在 `*/target/site/jacoco/index.html`。

覆盖率阈值按模块设、不统一 80%，理由见 ADR-0017。抬阈值时先确认真补了
行为测试，而不是加 exclude。

## 差分测试需要真库

`cairn-common-exec` 的差分测试跑真库，本地没起库时会跳过（打印原因）。
CI 里起 MySQL 与 PostgreSQL 的 service container，并且**检查它们没被跳过** ——
「绿着什么都没验」是这里要防的事。详见 [docs/local-dev.md](docs/local-dev.md)。

## 最重要的约定

**新增任何「拒绝」场景时，先写负向测试。**

ADR-0001 承诺「证明不了就不给数字」。这个承诺只靠测试守护 ——
一旦某次重构让一个拒绝悄悄变成「返回数字」，CI 必须立刻红。
参考 `cairn-common-spec/src/test/java/com/liusongbo/cairn/spec/plan/PathCardinalityTest.java`。

## 代码风格

- 类与方法上的注释解释**为什么**，不解释做了什么
- 值类型用 `record`，不可变
- 包结构：`ossie`（外部格式映射）/ `model`（内部语义）/ `ir`（查询中间表示）
  / `plan`（规划与判定）/ `emit`（方言渲染）；根包统一为
  `com.liusongbo.cairn.<module>`（随项目历史保留的包名，不单独重命名）
- Web 层是单一 Spring MVC 应用（`CairnApplication`）：控制器在 `web.controller`，
  业务在 `web.service`，请求体是 `web.dto` 下的强类型 record，响应统一走
  `Result<T>` 封套；全栈用 Jackson 3（`tools.jackson`）
- 错误信息写给使用者看，不是写给编译器看
