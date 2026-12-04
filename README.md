# AI 中台

参考 `AI 中台 · 控制台原型.html` 搭建的前后端分离控制台。前端使用 React 19、TypeScript、Vite、Ant Design；服务端使用 Java 21、Spring Boot 3、MyBatis、PostgreSQL。网关采用独立的 Spring Cloud Gateway 服务。

## 项目结构

```text
frontend/                 React + TypeScript 前端
backend/                  Maven 后端聚合工程
  platform-api/            Spring Boot 控制面 API
  gateway/                 Spring Cloud Gateway 数据面
docker-compose.yml         可选的本地 PostgreSQL
workflow/SKILL.md          分发给 LLM 用户的应用构建 Skill
workflow/scripts/          Skill 调用的中台生命周期上报脚本
AI 中台 · 控制台原型.html  原型参考
```

## 本地开发

先安装 Node.js 20+、JDK 21 和 Maven 3.9+。本地 PostgreSQL 可用 Docker Compose 启动；若已有 PostgreSQL，直接设置 `DATABASE_URL`、`DATABASE_USER`、`DATABASE_PASSWORD` 指向该实例即可。仓库不依赖 Redis。

前端终端：

```bash
cd frontend
npm install
npm run dev
```

另开终端从 `backend/` 启动平台 API 和网关：

```bash
cd backend
mvn -pl platform-api spring-boot:run
mvn -pl gateway spring-boot:run
```

前端地址为 `http://localhost:5173`，平台 API 为 `http://localhost:8080`，网关为 `http://localhost:8081`。Flyway 首次启动时会建立 PostgreSQL 表并导入示例路由。前端开发服务器将 `/api` 代理到平台 API。

## 网关设计

Spring Cloud Gateway 适合原型要求的 Host/Path 路由和 Actuator 管理能力。控制面路由存储位于 PostgreSQL `gateway_route`，保存编辑会生成草稿，发布操作将草稿置为 `PUBLISHED`。平台向网关内部暴露 `/api/gateway/routes/published`；网关通过自定义 `RouteDefinitionLocator` 拉取已发布路由，并每 10 秒发布 `RefreshRoutesEvent` 刷新实例（可用 `ROUTE_REFRESH_MS` 调整）。这版不需要 Redis。

不要将 Actuator Gateway 写接口暴露到公网。OIDC issuer、JWT 验签密钥、内网 CIDR、访问审计和密钥需通过环境配置与 Secret 注入，仓库默认值只用于本地开发。当前路由的编辑/发布/刷新可用；路由级限流、熔断和 OIDC 仍需在后续接入对应运行时过滤器。

## 将构建 Skill 分发给用户

将 `workflow/` 目录整体提供给用户的 LLM，其中包含 `SKILL.md` 和 `scripts/platform_workflow.py`。脚本使用标准库 Python，通过 `PLATFORM_API_URL`、`PLATFORM_TOKEN`、`PLATFORM_PUBLIC_BASE_URL` 和 `PLATFORM_GATEWAY_HOST` 配置中台接入；支持创建应用/构建记录、上报步骤与日志、管理 TODO、发布 Gitee/前后端地址及项目路径网关路由。生产令牌应由平台安全地签发和保管。

构建详情页按新控制台原型展示 LLM/Skill 阶段、平台部署阶段、TODO、可筛选日志和最终交付地址。

## 当前原型映射

目前概览、应用、构建、审批、治理、用户权限、Skill/MCP 的演示记录均由 `/api/platform/{resource}` API 持久化至 PostgreSQL 的 JSONB 记录表；网关路由使用独立的强类型表。登录身份仍为演示管理员，尚未接入企业 OIDC SSO；构建目前是演示记录，不会实际调用 CI、镜像仓库或 Kubernetes。
