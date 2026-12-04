# ADR 0002：采用 Apache Ossie 作为模型格式

- 状态：接受
- 日期：2026-12-04

## 背景

语义层项目必须回答第一个问题：**模型用什么格式描述？**

两条路：

1. 自造一套 DSL（YAML 或自定义语法），完全贴合自己的需求
2. 采用已有的开放规范

## 决策

采用 **Apache Ossie**（原 Open Semantic Interchange / OSI）作为唯一的模型输入与输出格式。
Cairn 不自造模型格式。

## Ossie 是什么

- 2025-11 由 Snowflake 发起，2026 年进入 Apache 孵化器，更名 Ossie
- Apache 2.0
- 由 Snowflake、dbt Labs、AtScale、Databricks、ThoughtSpot、Lightdash、Starburst、
  Cube、Salesforce、RelationalAI 等共同维护
- 分四层规范：
  1. **模型定义**（`spec.md` + 可移植 SQL 表达式子集 `expression_language.md`）
  2. **关系查询接口**（draft）
  3. **宽表查询接口**（draft）
  4. **本体**（ontology）

## 理由

### 1. 格式已经是标准，自造等于自绝于生态

2026 年的现实是：MetricFlow、Cube、AtScale、Looker、Snowflake Semantic Views
都能被映射到 Ossie 规范。Ossie 仓库自带 8 个语义层的字段映射表。

如果一个语义层项目自造格式，用户要付出两份成本：
学你的格式，以及把已有模型迁过来。而 Ossie 用户可以**直接用自己的现有模型**。

### 2. 转换器已经存在

`apache/ossie-converters` 提供 MetricFlow / GoodData / Polaris / Salesforce 的双向转换。
这意味着：

- dbt 用户可以把 `semantic_models` 直接转成 Ossie 文档喂给 Cairn
- Cairn 不吃亏：不需要自己实现 dbt 的解析

### 3. 规范里已经包含了 Cairn 想做的事情

本项目的核心差异是「本体层做实际推理」。而 Ossie 的第四层就是本体规范，
里面有 `extends` / `requires` / `derived_by` / `identify_by` —— 正好是设计文档 §4 需要的。

**Ossie 定义了本体格式，但没有提供参考实现引擎。**
这是真实存在的真空，也正是 Cairn 的立足点：
实现 OSSie 本体层的可执行部分，加上正确性优先的编译内核。

### 4. 有机器可读的 schema

Ossie 仓库自带 `ossie-schema.json` 与 `spec.yaml`。
Java 侧可以直接用 JSON Schema 做结构校验，不需要手写解析器的容错逻辑。

## 后果

### 好的影响

- 用户零迁移成本（若已有 dbt / MetricFlow 模型）
- 规范演进由社区推动，Cairn 只需跟进
- 如果 Ossie 成为事实标准，Cairn 自动被生态接纳

### 不好的影响

- **规范还是 draft（0.3.0.dev0）**，schema 会变。需要版本化适配层。
- **官方 SDK 是 Python**（Pydantic v2）。Java 侧要自己维护映射。
- **规范不一定覆盖 Cairn 全部需要。** 例如 Ossie 的 relationships 里没有显式的
  「基数」字段（靠 `from`/`to` 的方向隐含）。Cairn 需要在内部派生基数信息。

### 缓解

1. 只在 **stable 字段**上建依赖。draft 标记的字段不进入编译路径。
2. CI 里跑 Ossie 官方 `compliance/` 测试夹具 —— 通过说明实现没跑偏。
3. 用 `nonportable_extensions` 承载 Cairn 特有的配置（例如显式的基数覆盖），
   保证文档仍能被其他工具读取。

## 被否决的替代方案

### 替代方案 A：自造 YAML 格式

否决理由：重复发明轮子，且把用户锁在本项目里。用户会问「我为什么要为你的格式重写模型」。

### 替代方案 B：直接读 dbt `semantic_models` YAML

否决理由：dbt 的格式绑定 dbt 项目结构（`models/` 目录、`ref()` 函数、profile）。
Cairn 要能脱离 dbt 单独使用。
**但可以通过 Ossie 转换器支持 dbt —— 那条路是通的。**

### 替代方案 C：支持多格式（Ossie + Cube + MetricFlow）

否决理由：第一版维护多套解析器会让核心编译逻辑无法收敛。
先做 Ossie，其他格式通过 Ossie 转换器间接支持。

## 待跟踪

- Ossie 0.3.0 正式发布时的 breaking change
- Ossie 是否会在 core-spec 里加显式基数（`multiplicity` 已在 ontology 层有，
  logical 层的 relationships 尚无）
- Java SDK 是否会出现（目前无）

## 参考

- apache/ossie GitHub 仓库与 `core-spec/spec.md`
- ossie.apache.org
- datus.ai, "Apache Ossie (OSI) vs dbt MetricFlow" (2026-08)
- Querio, "Open Source Semantic Layer: What Each Project Actually Opens" (2026-11)
