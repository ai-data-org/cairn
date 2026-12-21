# ── 构建阶段 1：前端 ──
#
# 单独一层：前端依赖与后端依赖互不影响，改 Java 代码不会重装 node_modules。
FROM node:22-alpine AS console

WORKDIR /build
# 先只拷清单，利用 Docker 层缓存 —— 依赖没变时这一步会命中缓存
COPY cairn-console/package.json cairn-console/package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY cairn-console/ ./
# 产物直接落到后端资源的目录里，第二阶段会拷过去
RUN npm run build

# ── 构建阶段 2：后端 ──
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /build
# 同上：先拷 pom，再拷源码。依赖层能复用。
COPY pom.xml ./
COPY cairn-common-spec/pom.xml cairn-common-spec/
COPY cairn-common-exec/pom.xml cairn-common-exec/
COPY cairn-common-ontology/pom.xml cairn-common-ontology/
COPY cairn-app-web/pom.xml cairn-app-web/
COPY cairn-app-mcp/pom.xml cairn-app-mcp/
# iam-client 没有发布到 Maven 中央仓库，先从公开的上游仓库装进构建镜像的本地仓库。
# 不装的话：干净的构建机上 cairn-app-web 会编译失败（找不到 com.liusongboyy.iam）。
RUN git clone --depth 1 https://github.com/ai-data-org/iam-platform.git /tmp/iam-platform \
 && mvn -B -q -f /tmp/iam-platform/pom.xml -DskipTests install -pl iam-client -am \
 && rm -rf /tmp/iam-platform
RUN mvn -B -q dependency:go-offline -DskipTests || true

COPY cairn-common-spec/src cairn-common-spec/src
COPY cairn-common-exec/src cairn-common-exec/src
COPY cairn-common-ontology/src cairn-common-ontology/src
COPY cairn-app-web/src cairn-app-web/src
COPY cairn-app-mcp/src cairn-app-mcp/src
# bin/cairn 与 examples 也要进构建阶段 —— 运行阶段从它拷
COPY bin bin
COPY examples examples

# 配置台的产物是 Maven 资源的一部分（打进 jar）
COPY --from=console /build/dist cairn-app-web/src/main/resources/console

# install 而不是 package：build-classpath 在**单模块**上跑时要能从
# 本地仓库解析兄弟模块（cairn-common-exec / cairn-common-ontology）。
# 只 package 的话它们不在仓库里，那一步会报「找不到构件」。
#
# 然后把依赖**拷成一个目录**，而不是记下 ~/.m2 里的绝对路径 ——
# 后者在运行镜像里根本不存在（那里没有 .m2）。
RUN mvn -B -q install -DskipTests \
 && mvn -B -q -pl cairn-app-web dependency:copy-dependencies \
      -DoutputDirectory=/build/libs -DincludeScope=runtime \
 && ls /build/libs | wc -l

# ── 运行阶段 ──
#
# 为什么不是 scratch 或 distroless：运维需要 jcmd / jstack 排查。
# 一个出了问题什么都看不了的最小镜像，在生产里是负债。
FROM eclipse-temurin:21-jre

# 非 root 运行。容器逃逸的门槛不该因为「图省事」降到零。
RUN groupadd --system cairn && useradd --system --gid cairn --create-home cairn

WORKDIR /app
# bin/cairn 是启动脚本，它按相对路径找 target/classes 与 cp.txt。
# 保持同样的目录结构，脚本就不用改。
COPY --from=build /build/bin/cairn /app/bin/cairn
COPY --from=build /build/cairn-app-web/target/classes /app/cairn-app-web/target/classes
COPY --from=build /build/cairn-common-spec/target/classes /app/cairn-common-spec/target/classes
COPY --from=build /build/cairn-common-exec/target/classes /app/cairn-common-exec/target/classes
COPY --from=build /build/cairn-common-ontology/target/classes /app/cairn-common-ontology/target/classes

# 依赖 jar 全部在 /app/libs。classpath 用通配符 —— Java 支持 `dir/*`，
# 它会把目录下所有 jar 都加进去，省得逐条列举（新增依赖时不会漏）。
COPY --from=build /build/libs /app/libs
RUN printf '/app/libs/*' > /app/cairn-app-web/target/cp.txt \
 && printf '/app/libs/*' > /app/cairn-common-spec/target/cp.txt
COPY --from=build /build/examples /app/examples

# 镜像里不跑 mvn：脚本发现 classes 与 cp.txt 都在就会直接 exec java。
# 这也意味着**镜像构建失败要在这里暴露**，而不是等到容器启动时才第一次编译。

RUN chown -R cairn:cairn /app
USER cairn

# 查询端点与配置台共用一个端口
EXPOSE 8080

# 健康检查打的是配置台的 /api/v1/meta —— 它不需要模型也不需要数据源，
# 进程活着就能答。用 /query 会让「没配数据源」被误判成「服务挂了」。
HEALTHCHECK --interval=30s --timeout=3s --start-period=20s --retries=3 \
  CMD wget -qO- http://127.0.0.1:8080/api/v1/meta >/dev/null || exit 1

# 默认从 Cairn 统一库加载已发布模型。**不加 --open** —— 那个开关只该在本地开发时出现，
# 而镜像的默认值会被直接搬进生产。
ENTRYPOINT ["/app/bin/cairn", "serve"]
