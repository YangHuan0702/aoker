# AI 中台

参考 `AI 中台 · 控制台原型.html` 搭建的前后端分离控制台。前端使用 React 19、TypeScript、Vite、Ant Design；服务端使用 Java 21、Spring Boot 3、MyBatis、PostgreSQL。网关采用独立的 Spring Cloud Gateway 服务。

## 项目结构

```text
frontend/                 React + TypeScript 前端
backend/                  Maven 后端聚合工程
  platform-api/            Spring Boot 控制面 API
  gateway/                 Spring Cloud Gateway 数据面
  executor/                Docker 构建与运行执行器
docker-compose.yml         本地 PostgreSQL 与 Executor
skills/build-system/       分发给 LLM 用户的应用构建 Skill
AI 中台 · 控制台原型.html  原型参考
```

## 本地开发

先安装 Node.js 20+、JDK 21、Maven 3.9+ 和 Docker。先设置下列 Executor 环境变量，再用 `docker compose up -d postgres executor --build` 启动本地 PostgreSQL 与 Executor（Compose 与 API 使用同一组配置）；若已有 PostgreSQL，直接设置 `DATABASE_URL`、`DATABASE_USER`、`DATABASE_PASSWORD` 指向该实例即可。仓库不依赖 Redis。

前端终端：

```bash
cd frontend
npm install
npm run dev
```

在 Compose 和 API 所在终端配置：

```bash
export EXECUTOR_TOKEN=local-executor-token
export PLATFORM_TOKEN=$EXECUTOR_TOKEN
export EXECUTOR_CALLBACK_URL=http://host.docker.internal:8080/api/executor/jobs
export EXECUTOR_SERVICE_HOST=172.17.0.1
docker compose up -d postgres executor --build
cd backend
mvn -pl platform-api spring-boot:run
# 在另一个配置相同环境变量的终端运行：
mvn -pl gateway spring-boot:run
```

前端地址为 `http://localhost:5173`，平台 API 为 `http://localhost:8080`，网关为 `http://localhost:8081`。Flyway 首次启动时会建立 PostgreSQL 表并导入示例路由。前端开发服务器将 `/api` 代理到平台 API。

平台 API 默认连接 `http://localhost:8090` 的 Executor。Docker Compose 中 Executor 使用 Docker Socket 构建和启动容器，并将运行服务映射到宿主机端口。Executor Compose 服务已把 `host.docker.internal` 映射到宿主机；平台 API 本地开发时可用它配置回调地址。`EXECUTOR_SERVICE_HOST` 必须是网关能访问的宿主机地址：Linux 本地网关可用 Docker bridge 网关（常见为 `172.17.0.1`），Docker Desktop 或容器化网关可用 `host.docker.internal`。`PLATFORM_TOKEN` 用于 Skill 提交和日志上报（默认回退到 `EXECUTOR_TOKEN`），`EXECUTOR_TOKEN` 用于内部任务及状态回调，必须在 API 与 Executor 两侧一致；两者未配置时部署接口拒绝访问。生产环境应通过 Secret 注入强随机值。`EXECUTOR_DOCKER_HOST` 用于 Executor 内部健康检查，`EXECUTOR_SERVICE_HOST` 用于网关访问容器。

部署请求示例：

```bash
curl -X POST http://localhost:8080/api/executor/jobs \
  -H "Authorization: Bearer $EXECUTOR_TOKEN" -H 'Content-Type: application/json' \
  -d '{"appId":"demo-app","repositoryUrl":"https://gitee.com/team/demo-app.git","branch":"main","commit":"替换为已推送的完整commitSHA","containerPort":8080,"healthPath":"/healthz","gatewayHost":"demo.apps.local","gatewayPath":"/demo"}'
```

接口返回 `buildId` 后，构建详情每 5 秒刷新一次 Executor 回传的拉取、构建、启动和健康检查日志；健康检查通过后平台自动创建并发布网关路由。Executor 当前以单容器 Dockerfile 为部署单元，采用健康检查后切换网关的蓝绿式替换；保留旧容器，不包含多副本分批滚动、连接排空、自动清理、镜像仓库或多容器编排。

Executor 挂载 Docker Socket，权限等同宿主机 Docker 管理权限；这个 MVP 应只部署在受信任的内网，并限制平台令牌和 Executor 端口的访问。运行容器有 CPU、内存、进程数和 Linux capability 限制，但构建阶段仍会执行仓库 Dockerfile 中的命令。

## 网关设计

Spring Cloud Gateway 适合原型要求的 Host/Path 路由和 Actuator 管理能力。控制面路由存储位于 PostgreSQL `gateway_route`，保存编辑会生成草稿，发布操作将草稿置为 `PUBLISHED`。平台向网关内部暴露 `/api/gateway/routes/published`；网关通过自定义 `RouteDefinitionLocator` 拉取已发布路由，并每 10 秒发布 `RefreshRoutesEvent` 刷新实例（可用 `ROUTE_REFRESH_MS` 调整）。这版不需要 Redis。

不要将 Actuator Gateway 写接口暴露到公网。OIDC issuer、JWT 验签密钥、内网 CIDR、访问审计和密钥需通过环境配置与 Secret 注入，仓库默认值只用于本地开发。当前路由的编辑/发布/刷新可用；路由级限流、熔断和 OIDC 仍需在后续接入对应运行时过滤器。

## 将构建 Skill 分发给用户

将 `skills/build-system/` 目录提供给用户的 LLM。Skill 支持新建应用和已有应用维护：每次维护独立创建构建记录，按分支/commit 测试、推送并部署；`deploy`/`wait` 工具把 Docker Executor 的逐行构建与健康检查日志写回同一构建记录。`main` 默认切生产路由，其他分支使用独立预览路由；新容器健康后才切换路由，旧容器保留以支持重新部署旧 commit 回滚。配置 `PLATFORM_API_URL`、`PLATFORM_TOKEN`、`PLATFORM_PUBLIC_BASE_URL` 和 `PLATFORM_GATEWAY_HOST` 后即可接入。生产令牌应由平台安全地签发和保管。

构建详情页按新控制台原型展示 LLM/Skill 阶段、平台部署阶段、TODO、可筛选日志和最终交付地址。

## 当前原型映射

目前概览、应用、构建、审批、治理、用户权限、Skill/MCP 记录均由 `/api/platform/{resource}` API 持久化至 PostgreSQL 的 JSONB 记录表；网关路由使用独立的强类型表。`POST /api/executor/jobs` 委托 Docker Executor 拉取 HTTPS Gitee 仓库、构建镜像、运行容器并回传日志；服务健康后由平台发布网关路由。此 MVP 直接调用 Docker daemon，不包含镜像仓库、多副本分批滚动或 Kubernetes。

## 维护发布与回归检查

维护时用 `start --existing` 创建独立构建记录，保留 `baseCommit`，使用 `deploy --commit <最终完整SHA>` 固定部署版本。未完成的 AI 阶段或 TODO 会阻止提交；已提交/已结束的记录不能再次部署。只有生产通道发布成功才更新应用线上版本，预览或失败构建不改变生产状态。

部署通道通过数据库表 `executor_deployment_slot` 排他占用；终态回调释放。同一通道已有运行任务时返回 409。Flyway 的 V8 迁移自动创建该表。路由发布、应用版本和构建终态在同一事务提交，失败则由持久化回调重试。Executor 数据卷的 `outbox/` 保留未确认的日志/状态，按顺序补传并去重；不要删除数据卷。日志含命令退出码、耗时和最后 200 行容器启动输出，不是持续的运行日志采集。

任务执行仍使用内存线程池，进程重启后不能自动续跑。重启中断时应先核实任务/容器状态，再由管理员处理遗留构建和通道锁。数据库迁移需兼容切换时的新旧应用；网关每 10 秒刷新，发布后仍需验证真实入口。旧容器暂由管理员在验收后清理。

```bash
python3 -m unittest discover -s skills/build-system/tests -q
cd backend
mvn test
cd ..
python3 backend/checks/run_checks.py
# 使用自定义 Maven 缓存时追加 --maven-repository /path/to/repository
cd frontend
npm run build
```

`LifecycleChecks` 使用内存 Mapper 替身检查分支隔离、旧路由保留、发布状态、并发提交和回调幂等，并用本机 HTTP 服务验证断网持久化、重启补传；不替代真实 PostgreSQL/Docker/网关的端到端验收。
