# ADR 0017：覆盖率门禁按模块设，CI 必须真跑差分测试

- 状态：接受
- 日期：2026-12-06

## 背景

`pom.xml` 里早就有 `<jacoco.line.coverage>0.80</jacoco.line.coverage>`，
但它只是一个属性 —— 没有 `jacoco:check` 绑到构建，也没有 CI。
也就是说这个数字从来没拦下过任何东西。

同时，项目的核心验证手段是**差分测试**（ADR-0005），它需要真库。
没有 CI 时，它在谁的机器上取决于那个人有没有起 MySQL，
而「连不上就跳过」的设计（合理，本地开发需要）让它在 CI 里
也可能「绿着跳过」。

## 决定

### 1. 覆盖率门禁绑到 `verify`，阈值按模块设

`jacoco:check` 绑到 `verify` 阶段。必须用 `mvn verify` 才触发 ——
`mvn test` 不会。这一点写在 CI 配置与 CONTRIBUTING 里。

阈值不是统一 80%：

| 模块 | 阈值 | 当前 | 理由 |
|---|---|---|---|
| cairn-common-ontology | 75% | 84% | 纯计算，图闭包，能穷举 |
| cairn-common-spec | 70% | 77% | 编译内核 |
| cairn-common-exec | 65% | 72% | 有 JDBC 与池化编排 |
| cairn-app-web | 60% | 65% | 入口代码多（main、启动、HTTP 装配） |
| cairn-app-mcp | 60% | 67% | 同上，且协议层一部分只能靠子进程测 |

**为什么不是统一 80%：**

- 统一 80% 在 IO 编排密集的模块上，要么靠 exclude 规则「做账」，
  要么逼出一堆断言覆盖率而非行为的测试。两种都比诚实的分模块阈值差
- 分模块阈值让「哪一块是薄弱环节」一眼可见 —— runtime 只有 60%，
  那是真实的，藏着它没有意义

门禁线是**下限**，不是目标。往上抬的时候先看是不是真的补了行为测试。

### 2. CI 必须让差分测试真跑

GitHub Actions 起 MySQL 8.4 与 PostgreSQL 17 的 service container，
把连接参数作为 `-D` 传给 surefire。

关键是最后一步：**检查差分测试没有被全部跳过**。
差分测试用 `assumeTrue` 在库不可用时跳过（本地开发需要这个行为），
但在 CI 里库一定在 —— 若还是跳过，说明配置坏了。
不做这项检查，一次 YAML 笔误就会让它「绿着什么都没验」。

检查只针对依赖真库的四个类（Differential / PathPlanning /
CompositeKey / SelfJoin），不查全局：Doris 没起，它的用例本来就该跳过。

### 3. Doris 不进 CI

单机 Doris 集群要 `--privileged`、改内核参数（`vm.max_map_count`、
关 swap、nofile），跑一次 8–15 分钟，失败常常是环境而非语义问题。
它留在本地：`./bin/doris-up.sh && mvn test`。

代价是 Doris 方言的回归只能在合并前由人跑。可接受 —— Doris 只在
「方言渲染」这一层不同，而那层由 MySQL 差分覆盖了大部分。

## 后果

### 好的

- 「80% 覆盖率」从注释变成会失败的构建
- 差分测试有机器守，不再依赖「谁的机器上起了库」
- 覆盖率的薄弱环节（runtime、mcp）是可见的数字，不是感觉

### 不好的

- CI 比纯单测慢（起两个数据库服务）
- Doris 上万一有方言回归，CI 抓不到

## 本地怎么跑

```bash
mvn verify        # 跑测试 + 覆盖率门禁
mvn test          # 只跑测试，不查覆盖率
```

覆盖率报告在 `<module>/target/site/jacoco/index.html`。
