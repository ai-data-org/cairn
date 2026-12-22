# ADR 0016：MCP 层的三个决定

- 状态：接受
- 日期：2026-12-06

## 背景

设计文档第 5 节早就写了 MCP server 的工具集，`cairn-app-mcp` 的 pom 从 M0
就存在，但一直是空模块。现在实现它。

实现时有三个地方的选择不显然，一旦选错，表现都是「看起来能用、实际在骗人」。
记下来。

## 决定

### 1. `get_dimensions` 的安全判定 = 逐个真编译，不另写规则

设计文档的原话是「只返回与该指标组合不会 fan-out 的维度」。

最初的实现设想是：从关系图上读基数，自己判断哪条路径会放大。
**否决了。** 因为「会不会 fan-out」不是图上能直接读出来的：

- 取决于该指标的 measure 属于哪张表
- 取决于路径选择（有多条路时选哪条）
- 取决于路径上有没有未声明基数的边

这三点全是 `Planner` 的逻辑。另写一套判定等于有两条规则，
而两条规则迟早会分歧 —— 分歧的表现是：

> `get_dimensions` 说「orders.region 安全」，agent 拿去
> `query_metrics`，被 `UNSAFE_FANOUT` 拒绝。

agent 会认为服务坏了。这比「一开始就不知道」更糟。

所以 `Toolbox.scanDimensions` **对每个维度真的调一次 `Cairn.compile`**。
代价是每维度一次编译（纯内存、毫秒级，维度通常几十个）；
收益是结论与查询路径**必然一致**，不需要维护第二套逻辑。

`ToolboxTest` 里有一条测试专门守这个不变式：
安全列表里的每一项都真能编译；不安全列表里的每一项都真被拒绝，
且拒绝原因与报告的完全一致。

### 2. 日志必须写 stderr，包括 logback 自己的状态输出

stdio 传输下 stdout 是 JSON-RPC 协议通道。**一行普通输出混进去，
客户端就报 parse error 并断开连接**，而错误信息只显示「解析失败」。

这个坑有两层：

- **第一层容易想到**：logback 的 appender 要指到 `System.err`
- **第二层不容易想到**：logback 初始化时会**自己**往 `System.out`
  打一堆 `|-INFO in ch.qos.logback...`。这发生在任何应用代码之前，
  appender 指向 stderr 也拦不住它。唯一办法是配置里关掉状态输出：

  ```xml
  <configuration debug="false" scan="false">
    <statusListener class="ch.qos.logback.core.status.NopStatusListener"/>
  ```

  或者用 `<statusListener>` 指向 stderr。

实测踩到过：第一版忘了第二层，本地手动跑看起来完全正常
（人眼看得到日志），从客户端跑整个失效。

`CairnMcpProtocolTest.serverStdoutHasOnlyProtocol` 起一个裸进程
读它的第一行 stdout 来守这个行为 —— 变异测试验证过：去掉
`NopStatusListener` 后这条测试立刻红。

### 3. 没配数据源时仍然启动，`query_metrics` 明说「只编译未执行」

两种做法：

- **A. 没数据源就拒绝启动。** 干净，但运维得先配好库才能接进客户端
- **B. 启动，`query_metrics` 返回 compiled + `executed:false` + 说明**

选 B。理由：

- agent 仍然能通过编译结果回答「这个查询是安全的」—— 那本身有价值
- 运维可以先接进客户端、验证工具列表、再补数据源
- 关键是**明说**。返回一个空的 `rows: []` 假装执行过，会让 agent
  以为「查询成功但没数据」。那正是本项目在防的失败模式：
  **看起来合理的错误答案**。

## 后果

### 好的

- `get_dimensions` 的承诺有测试保证，不是口头约定
- stdout 纪律有回归测试，不会因为某人改日志配置而悄悄破掉
- 没有数据源也能接进来，降低首次接入门槛

### 不好的

- `get_dimensions` 是 O(维度数) 次编译。维度数爆炸时（比如几千个字段）
  会变慢。优化点是「先按 dataset 分组、同组共用一次路径判定」，
  但那要等真的出现这种模型再说 —— 现在优化是过早优化
- 最初只做了 stdio 传输。远程/多客户端场景已由 [ADR-0040](0040-mcp-http-transport.md) 的 HTTP/SSE 传输补上

## 被否决的替代方案

### A. 自己写 JSON-RPC 而不引官方 SDK

MCP 有初始化握手、能力协商、会话管理、错误码约定。手写这些没有价值，
而写错的表现是「客户端连上了但看不到工具」—— 没有协议层可观测性时极难排查。

代价是引入 reactor 依赖（SDK 是响应式的），但只在 cairn-app-mcp 模块，
不影响 spec/runtime 的「无框架」定位。

### B. 在 stdout 里输出一行 "server started" 之类

**绝对不行。** 任何非 JSON-RPC 的输出都会破坏协议。
所有提示、警告、usage 都写 stderr。
