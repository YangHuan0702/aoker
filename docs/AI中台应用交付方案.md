# AI 中台应用交付方案

## 1. 方案目标

AI 中台面向“从需求生成代码，到应用可访问”的完整交付过程，统一管理应用身份、代码仓库、构建记录、CI、部署和网关入口。

业务用户只需要描述需求并验收结果。Agent 负责生成代码、执行项目自检、提交并推送代码、上报交接状态。中台负责校验交接数据、触发和轮询 Jenkins、核验实际构建结果、发布网关路由，并向 Agent 返回最终状态。

方案需要满足以下目标：

- 前端和后端使用独立仓库、独立构建记录和独立发布流程。
- 每次发布都绑定明确的 `systemId`、`appId`、仓库、分支、commit 和镜像 tag。
- 用户端不需要安装或操作 Helm、kubectl，也不需要知道集群内部地址。
- CI、CD 和网关发布按顺序执行，前置阶段未成功时不能跳过。
- Jenkins 返回的实际 commit、项目类型和部署参数必须经过中台核验。
- 网络超时、响应丢失和重复请求不能造成重复构建或重复部署。
- 失败可以从对应阶段重试，并保留历史尝试和失败原因。

## 2. 总体分工

```mermaid
flowchart LR
    U[业务用户] --> A[Agent / Skill]
    A -->|生成代码、自检、push、pushed、wait| G[Gitee]
    A -->|交接和查询| P[AI 中台 platform-api]
    P -->|触发和轮询 CI| JCI[Jenkins common-ci]
    P -->|触发和轮询 CD| JCD[Jenkins common-cd]
    JCI -->|构建镜像并推送| H[Harbor]
    JCD -->|部署镜像并检查 rollout| K[Kubernetes]
    P -->|写入路由| R[Gateway 路由表]
    R --> GW[Gateway]
    GW --> APP[前端 / 后端 Service]
```

### 2.1 Agent

Agent 运行在用户项目目录中，负责以下工作：

- 根据业务需求选择系统名称和组件。
- 使用固定模板生成前端或后端项目。
- 创建或复用 Gitee 私有仓库。
- 写入项目绑定信息，例如 `systemId`、`appId`、`component` 和 `pathPrefix`。
- 执行真实的构建、自检和检查命令。
- 记录检查命令、退出码、commit 和干净工作区状态。
- 推送自检通过的 commit。
- 调用 `pushed` 上报交接，并使用 `wait` 等待发布完成。

Agent 不负责 Kubernetes 部署、网关配置和伪造发布成功状态。

### 2.2 AI 中台

platform-api 是流程控制面，负责：

- 管理系统、应用和构建记录。
- 校验构建归属和提交上下文。
- 接收代码推送完成事件。
- 自动推进 CI、CD 和网关阶段。
- 持久化 Jenkins 请求、响应、queue URL、build URL、参数快照和日志。
- 核验 Jenkins 实际构建 commit、项目类型和 CD 参数。
- 处理失败、重试、并发点击和轮询异常。
- 发布网关路由并更新应用发布信息。

### 2.3 Jenkins

Jenkins 负责执行实际工程操作：

- `common-ci` 检出指定 commit，执行项目构建和检查，构建并推送镜像。
- `common-cd` 使用指定镜像和部署参数发布 Kubernetes 资源，并执行 rollout 就绪检查。

Jenkins 的成功结果只是必要条件。中台还必须核验 Jenkins 实际使用的 commit、参数和应用类型。

### 2.4 Gateway

Gateway 根据中台写入的路由表转发外部请求：

- 前端使用 `/<systemId>/` 路径。
- 后端使用 `/<systemId>/api/` 路径。
- 后端路由优先级高于前端路由。
- 上游地址使用 Kubernetes Service DNS。

## 3. 核心身份模型

### 3.1 系统、应用和构建

| 对象 | 含义 | 示例 |
| --- | --- | --- |
| `systemId` | 一个完整系统的稳定标识，前后端共享 | `sales-report` |
| `appId` | 一个可独立构建和部署的组件标识 | `sales-report-backend` |
| `component` | 组件类型，只允许 `frontend` 或 `backend` | `backend` |
| `buildId` | 一次构建交付任务的唯一标识 | `b_20261221_001` |
| `pathPrefix` | 系统的网关路径前缀 | `/sales-report` |

前后端使用独立应用和独立仓库：

```text
systemId: sales-report
├── appId: sales-report-backend   component=backend
└── appId: sales-report-frontend  component=frontend
```

`appId` 必须满足 `<systemId>-<component>`。构建的应用、仓库、分支和系统上下文在接管后由服务端保护。

### 3.2 一次构建绑定的发布上下文

构建记录至少绑定以下信息：

- `buildId`
- `systemId`
- `appId`
- `component`
- `repositoryUrl`
- `branch`
- `commit`
- `imageTag`
- `pathPrefix`
- CI 参数和 Jenkins queue/build 地址
- CD 参数快照和 Jenkins queue/build 地址
- 阶段进度、日志、失败原因和历史尝试

同一个 `buildId` 的重试沿用原始 commit 和镜像 tag，确保重试不会变成一份未记录的新版本。

## 4. 端到端流程

### 4.1 创建或维护应用

1. Agent 根据业务需求确定系统名称和组件。
2. `start --component backend` 或 `start --component frontend` 创建应用登记和初始构建。
3. 首个组件生成 `systemId`，后续组件复用同一个 `systemId`。
4. 中台返回 `appId`、`buildId`、仓库地址和 `pathPrefix`。
5. Agent 在项目中保存 `.aoker/app.json` 等绑定信息，并安装项目规则、Skill 和 Hook。
6. 维护已有系统时，`start --existing` 复用已有绑定并创建新的 `buildId`。

### 4.2 Agent 阶段

Agent 在调用 `pushed` 之前必须完成：

1. 需求阶段和项目检查阶段。
2. 组件代码实现。
3. 实际构建或测试命令。
4. 全部 TODO。
5. 记录与当前 commit 绑定的检查证据。
6. 保持工作区干净。
7. 将同一个 commit 推送到登记的 Gitee 仓库。

平台要求检查证据包含：

- 完整 Git commit SHA。
- 检查命令。
- 退出码为 `0`。
- 工作区干净。
- 检查完成时间。
- 证据中的 commit 与上报 commit 完全一致。

### 4.3 交接到中台

Agent 调用：

```bash
python "$WORKFLOW" pushed \
  --build-id "$BUILD_ID" \
  --commit "$COMMIT_SHA" \
  --message "代码已推送到远程仓库"
```

中台收到请求后：

1. 锁定当前构建记录。
2. 校验 token、应用身份、仓库、分支和组件。
3. 校验 commit 和 image tag 格式。
4. 校验所有必要阶段、TODO 和检查证据。
5. 将 `gitee-push` 标记为成功。
6. 保存 `pipelineSubmittedAt`。
7. 生成 CI 交接状态 `CI_PENDING`。
8. 返回 `buildId`、应用身份和当前状态。

重复上报同一个构建、commit 和 image tag 时直接返回已有状态。上下文不一致时返回冲突，防止一次构建被替换成另一份代码。

### 4.4 CI 阶段

中台从 `CI_PENDING` 进入 `CI_QUEUED`：

1. 校验 Jenkins `common-ci` 任务已经注册 `PROJECT_TYPE` 参数。
2. 根据构建记录生成 CI 参数。
3. 通过 Basic Auth 调用 `buildWithParameters`。
4. 保存 Jenkins 返回的 queue URL 和响应。
5. 进入轮询。

CI 参数如下：

| 参数 | 来源 |
| --- | --- |
| `GIT_URL` | 构建绑定的仓库地址 |
| `GIT_BRANCH` | 构建绑定的分支 |
| `GIT_COMMIT` | 本次交接的完整 commit |
| `APP_NAME` | 当前组件 `appId` |
| `IMAGE_TAG` | 构建镜像 tag，默认使用 commit |
| `PROJECT_TYPE` | 应用 `component`，值为 `frontend` 或 `backend` |

轮询时中台按照以下顺序处理：

1. queue 尚未生成 executable，保持 `CI_QUEUED`。
2. queue 生成 executable，记录 build URL 和 build number，进入 `CI_RUNNING`。
3. Jenkins 构建完成后检查 `result`。
4. 从 Jenkins SCM 信息中核验 `lastBuiltRevision.SHA1` 是否等于目标 commit。
5. 从 Jenkins 参数中核验 `PROJECT_TYPE` 是否等于应用 `component`。
6. 只有结果为 `SUCCESS`、commit 匹配、项目类型匹配时，CI 才算成功。

CI 成功后：

- `ci.status = SUCCESS`
- 写入 `ci.verifiedCommit`
- `ci-build` 阶段标记为成功
- 构建进入 `CD_QUEUED`

### 4.5 CD 阶段

中台只允许经过 CI 核验的构建进入 CD。首次进入 CD 时保存不可变的参数快照：

| 参数 | 说明 |
| --- | --- |
| `APP_NAME` | 当前组件 `appId` |
| `IMAGE_TAG` | CI 已验证的镜像 tag |
| `HARBOR_HOST` | Harbor 地址 |
| `HARBOR_PROJECT` | Harbor 项目 |
| `NAMESPACE` | Kubernetes namespace |
| `REPLICAS` | 副本数 |
| `CONTAINER_PORT` | 容器端口 |

中台调用 `common-cd/buildWithParameters`，保存 CD queue URL。轮询过程为：

1. queue 未生成 executable，保持 `CD_QUEUED`。
2. 生成 executable 后进入 `CD_RUNNING`。
3. Jenkins 完成后检查结果是否为 `SUCCESS`。
4. 读取 Jenkins 实际构建参数。
5. 将所有实际参数与本次 CD 参数快照逐项比较。
6. 只有参数完全一致时才进入 `GATEWAY_QUEUED`。

CD Pipeline 负责创建或更新 Kubernetes 资源，并在 rollout 就绪后才返回成功。Agent 和 platform-api 不直接操作集群。

### 4.6 网关发布阶段

进入 `GATEWAY_QUEUED` 后，中台执行网关发布：

1. 再次确认 CI commit 已核验。
2. 确认 CD 状态为 `SUCCESS`。
3. 确认应用身份和 `pathPrefix` 合法。
4. 生成 Kubernetes Service URI。
5. 写入或更新网关路由。
6. 更新应用记录和公开访问地址。
7. 将 `gateway-publish` 标记为成功。
8. 将构建状态置为 `PUBLISHED`。

路由规则如下：

| 组件 | 路径 | 上游 |
| --- | --- | --- |
| 后端 | `/<systemId>/api/**` | `<appId>.<namespace>.svc:<servicePort>` |
| 前端 | `/<systemId>/**` | `<appId>.<namespace>.svc:<servicePort>` |

后端路由使用更高优先级，避免前端通配路径吞掉 API 请求。

### 4.7 Agent 等待和交付判断

Agent 每 5 秒查询：

```text
GET /api/platform/builds/<buildId>
```

组件发布成功必须同时满足：

- 构建 `status = PUBLISHED`
- `ci.status = SUCCESS`
- `cd.status = SUCCESS`
- `gateway-publish.status = SUCCESS`

首次交付完整系统时，前端和后端两个 `buildId` 都成功后才报告系统上线。上线后应验证页面、静态资源、深层链接和真实 API 请求。

## 5. 状态机

```mermaid
stateDiagram-v2
    [*] --> BUILDING
    BUILDING --> CI_PENDING: pushed
    CI_PENDING --> CI_QUEUED: 触发 common-ci
    CI_QUEUED --> CI_RUNNING: Jenkins 生成 executable
    CI_RUNNING --> CD_QUEUED: CI 成功且 commit/类型匹配
    CD_QUEUED --> CD_RUNNING: Jenkins 生成 executable
    CD_RUNNING --> GATEWAY_QUEUED: CD 成功且参数匹配
    GATEWAY_QUEUED --> PUBLISHED: 路由发布成功

    CI_PENDING --> CI_FAILED: 触发失败
    CI_QUEUED --> CI_FAILED: 取消、结果失败或核验失败
    CI_RUNNING --> CI_FAILED: 结果失败或核验失败
    CD_QUEUED --> CD_FAILED: 触发失败或任务失败
    CD_RUNNING --> CD_FAILED: 结果失败或参数核验失败
    GATEWAY_QUEUED --> GATEWAY_FAILED: 路由发布失败

    CI_FAILED --> CI_PENDING: 重试 CI
    CD_FAILED --> CD_QUEUED: 重试 CD
    GATEWAY_FAILED --> GATEWAY_QUEUED: 重试网关
```

### 5.1 状态含义

| 状态 | 含义 |
| --- | --- |
| `BUILDING` | Agent 仍在开发、自检或填写 TODO |
| `CI_PENDING` | 已完成交接，等待中台触发 CI |
| `CI_QUEUED` | Jenkins CI 已提交，等待 executable |
| `CI_RUNNING` | Jenkins CI 正在执行 |
| `CD_QUEUED` | CI 已验证，等待触发或轮询 CD |
| `CD_RUNNING` | Jenkins CD 正在执行 |
| `GATEWAY_QUEUED` | CD 已验证，等待发布网关 |
| `PUBLISHED` | 组件已部署并可通过网关访问 |
| `CI_FAILED` | CI 触发、执行或核验失败 |
| `CD_FAILED` | CD 触发、执行或参数核验失败 |
| `GATEWAY_FAILED` | 网关写入或发布失败 |

## 6. API 入口

### 6.1 Agent 交接

```http
POST /api/cicd/builds/{buildId}/pushed
Authorization: Bearer <platform-token>
Content-Type: application/json
```

请求至少包含：

```json
{
  "commit": "完整 commit SHA",
  "repositoryUrl": "已登记仓库地址",
  "branch": "main",
  "imageTag": "镜像 tag",
  "message": "代码已推送到远程仓库"
}
```

### 6.2 等待状态

```http
GET /api/platform/builds/{buildId}
```

返回构建状态、进度、日志、CI/CD 信息、网关地址和失败原因。

### 6.3 手动执行阶段

```http
POST /api/platform/builds/{buildId}/stages/CI
POST /api/platform/builds/{buildId}/stages/CD
POST /api/platform/builds/{buildId}/stages/GATEWAY
```

手动执行与定时轮询使用同一条记录锁，已经开始或已成功的阶段不会重复提交。

### 6.4 兼容入口

旧客户端可以继续调用：

```http
POST /api/cicd/builds/{buildId}/ci
```

新流程优先使用 `pushed`，因为它明确表达“代码已经推送完成”，并保留中台自动接管的边界。

## 7. 失败、重试和并发控制

### 7.1 失败原则

失败记录必须包含：

- 失败阶段。
- 当前状态。
- 中台或 Jenkins 返回的实际错误。
- 相关 queue/build URL。
- 失败发生时间。
- 可供操作员查看的日志。

客户端不能把本地检查成功当成 CI 成功，也不能把 Jenkins 请求提交成功当成部署成功。

### 7.2 重试原则

| 失败阶段 | 重试动作 | 复用内容 |
| --- | --- | --- |
| CI | 重新提交 CI | 原 commit、仓库、分支、镜像 tag |
| CD | 重新提交 CD | 已通过 CI 的镜像和 CD 参数快照 |
| 网关 | 重新发布路由 | 已完成部署的 Service 和路由上下文 |

每次重试增加 `retryCount`，并将旧状态保存到 `pipelineAttempts`。源码或 commit 发生变化时必须创建新构建，不能在旧构建上覆盖代码上下文。

### 7.3 幂等和锁

- 构建交接、手动触发和定时轮询都锁定当前构建记录。
- Jenkins queue/build URL 持久化后，轮询失败只等待下一轮，不重新提交任务。
- `pushed` 重复上报同一个上下文时返回已有结果。
- 已进入执行或完成状态的阶段拒绝重复触发。
- 数据库更新和状态变更使用事务，外部 Jenkins 调用失败后单独记录失败，避免 PostgreSQL 事务处于回滚状态。

## 8. 安全和边界

- Agent 到平台 API 使用 Bearer token。
- platform-api 到 Jenkins 使用 Basic Auth。
- Jenkins 凭据只从运行环境或 Secret 读取。
- 凭据不作为 Jenkins 构建参数、URL 查询参数或业务日志保存。
- Jenkins queue/build URL 必须属于配置的 Jenkins origin，防止服务端请求被重定向到未授权地址。
- 仓库地址、系统、应用、分支和 commit 必须与构建记录一致。
- `PROJECT_TYPE` 只允许 `frontend` 和 `backend`。
- `pathPrefix`、`appId` 和部署参数经过格式和归属校验。
- 服务端拥有 CI/CD、路由和发布字段，客户端不能通过普通记录更新接口覆盖这些字段。

## 9. 部署配置边界

业务项目仓库只包含源码、依赖和根目录 Dockerfile。平台管理员维护以下平台级配置：

- Jenkins CI/CD 地址和凭据。
- Harbor 地址和项目。
- Kubernetes namespace、副本数和端口默认值。
- platform-api、gateway 和 PostgreSQL 的运行配置。
- Gateway 路由表和认证、限流、重试、熔断配置。

应用登记可以保存具体部署参数。构建进入 CD 后，中台保存参数快照，后续重试沿用该快照，避免应用配置在执行中变化导致同一构建部署出不同结果。

## 10. 运行和排障

### 常规检查顺序

1. 查看构建状态和失败阶段。
2. 查看中台保存的 Jenkins 请求参数、响应、queue URL 和 build URL。
3. 打开对应 Jenkins Console Output，定位第一条真实错误。
4. 检查 CI 实际 commit 和 `PROJECT_TYPE`。
5. 检查 CD 实际参数是否与快照一致。
6. 检查 Kubernetes rollout 和 Service 端口。
7. 检查网关路由的 host、path 和 URI。

### 常见问题

- Jenkins 任务没有注册 `PROJECT_TYPE`：中台在触发前拒绝提交，需要先更新任务参数化配置。
- CI 成功但 commit 不匹配：拒绝进入 CD，需要检查 Jenkins checkout 逻辑和提交参数。
- CI 成功但项目类型不匹配：拒绝进入 CD，需要检查 `common-ci` 参数和构建记录的 `component`。
- CD 成功但参数不匹配：拒绝发布网关，需要检查 Jenkins Pipeline 是否丢失或修改参数。
- 网关返回 404：检查 `pathPrefix`、host 和路由是否处于 `PUBLISHED`。
- 页面可以访问但 API 失败：检查后端路由的 `/api/` 前缀、Service 端口和后端容器端口。
- Jenkins 轮询暂时失败：中台保留当前任务，不重复提交，下一轮继续查询。

## 11. 交付验收标准

一个组件只有同时满足以下条件才算交付完成：

- 代码已推送到登记仓库。
- 中台已接受对应 commit。
- Jenkins CI 成功。
- Jenkins 实际构建 commit 与交接 commit 一致。
- Jenkins 实际 `PROJECT_TYPE` 与应用组件一致。
- 镜像已推送到目标 Harbor。
- Jenkins CD 成功并完成 rollout 检查。
- Jenkins 实际 CD 参数与中台快照一致。
- Gateway 路由已发布。
- 页面、静态资源或 API 入口已通过真实请求验证。

完整系统还需要前端和后端两个组件分别达到上述标准，并完成联调。

## 12. 方案边界和后续演进

当前方案将发布控制集中在 platform-api，Jenkins 只负责实际构建和部署，Gateway 只负责流量转发。后续如果需要支持审批、灰度、回滚、多个集群或多环境，应继续扩展构建状态和发布参数模型，并保留“服务端持有发布事实、客户端只上报证据”的原则。
