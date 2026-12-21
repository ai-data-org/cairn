# Cairn 文档索引

Cairn 是一个只输出可证明正确数字的语义层。下面按阅读目的整理文档。

## 快速上手

| 文档 | 适合谁 | 内容 |
|---|---|---|
| [README](../README.md) | 所有人 | 项目定位、架构、配置、控制台、IAM、Docker、MCP |
| [上手指南](getting-started.md) | 第一次使用的人 / 使用者 | 技术栈、Docker 与本地运行、Web 控制台每个页面的操作 SOP、HTTP API / CLI / MCP 速查、排错 |
| [SOP](sop.md) | 第一次使用的人 | 从零建模型 → 体检 → 发布 → 本体 → 查询的完整步骤 |
| [示例：零售](../examples/retail/README.md) | 想走一遍完整案例的人 | 建表、本体、模型与查询演示 |
| [示例：便利店](../examples/c-store/README.md) | 想落地真实行业模型的人 | 组织/品类层级、日快照、退款负数行与口径校验 |
| [本地开发](local-dev.md) | 贡献者 | 真库差分测试、Apache Doris、IAM 本地联调、CI |

## 设计与决策

| 文档 | 内容 |
|---|---|
| [设计稿](design.md) | 问题定义、总体架构、编译管线、本体、MCP、测试策略 |
| [设计稿（HTML）](design.html) | 设计稿的单页可视化版本 |
| [Apache Ossie 入门](ossie-primer.html) | Ossie 模型格式导读与 Cairn 的刻意偏离 |
| [ADR 索引](decisions/README.md) | 38 条架构决策记录（含背景、取舍与后果） |
| [与 Datus-agent 的对比](datus-comparison.md) | 同赛道两种正确性立场 |
| [Agent 路线](agent-roadmap.md) | 从语义接口到证据包的能力演进 |
| [产品规划](product-plan.md) | 早期企业化阶段规划（M6–M8 已落地，保留作历史记录） |
| [端点迁移计划](plans/endpoint-to-spring-mvc.md) | Spring MVC 迁移的已完成计划记录 |

## 运维与贡献

- [贡献指南](../CONTRIBUTING.md) —— 构建、测试、代码风格与负向测试约定
- [环境变量模板](../.env.example) —— 所有 `CAIRN_*` / `IAM_*` 变量及占位符
- [CI 工作流](../.github/workflows/ci.yml) —— MySQL/PostgreSQL 差分测试、覆盖率门禁、控制台构建
- [许可](../LICENSE) 与 [NOTICE](../NOTICE) —— Apache License 2.0 与第三方归属

## 关于文档语言

文档目前以中文撰写，代码注释也主要使用中文；欢迎补充英文文档或改进翻译。
