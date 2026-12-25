# AI 中台

AI 中台负责记录应用构建生命周期，并在代码推送后自动触发 Jenkins CI、独立 Jenkins CD Pipeline 和网关发布。用户电脑上的 Agent 负责生成代码、自检、推送 Gitee 和上报 CI 前的日志。推送完成后，Agent 每 5 秒查询中台对应构建记录，等待完成状态。

控制台同时提供 AI 能力工作区，覆盖模型接入、AI 应用与 Prompt 版本、知识库向量检索、受控 HTTP 工具、单样例评测和调用观测。AI 能力由 platform-api 统一代理，模型和工具凭据通过运行环境变量引用。

## 项目结构

```text
ai-center-web/                         React + TypeScript + Vite 控制台
platform-api/                          平台 API、CI/CD 编排、构建日志和网关控制面
gateway/                               Spring Cloud Gateway 数据面
pom.xml                                两个后端服务共用的 Maven 父工程
Jenkinsfile.backend                    后端校验、镜像构建与推送
skills/build-system/                   分发给用户的新建与维护 Skill
```

应用统一由 Jenkins 的 `common-ci` 构建镜像，再由独立的 `common-cd` 部署到 Kubernetes；platform-api 负责参数、状态轮询、失败重试与网关编排。原 deploy-server 模块及部署回调接口已移除。

## CI/CD 链路

1. Agent 自动生成系统名称、systemId 和 PathPrefix，通过 Gitee API 为前后端创建独立私有仓库。首个组件调用 `start --component backend`，后续组件复用返回的 systemId；用户端仅生成代码、自检、推送和上报，中台自动完成 Kubernetes 部署及网关发布。
2. Agent 对两个仓库各自调用 `pushed` 上报推送日志和 commit。AI 中台原子保存交接状态，后台自动向 Jenkins 发起构建，各自追踪 `buildId`、commit、镜像与 Jenkins CI/CD queue/build。
3. 每个仓库使用自己的根目录 Dockerfile 和依赖文件。Jenkins CI 的 URL 编码表单参数为 `GIT_URL`、`GIT_BRANCH`、`GIT_COMMIT`、`APP_NAME`、`IMAGE_TAG`、`PROJECT_TYPE`，`PROJECT_TYPE` 根据登记应用的 `component` 自动传入 `frontend` 或 `backend`，其中 `APP_NAME` 分别为 `<系统标识>-frontend` 和 `<系统标识>-backend`。
4. Jenkins 公共任务按 `GIT_COMMIT` 检出指定提交，并执行项目构建与检查。中台触发前检查 Jenkins 任务已注册 `PROJECT_TYPE`，轮询时核对实际构建参数与应用类别一致，并从 Git SCM `lastBuiltRevision.SHA1` 核验实际构建的 commit。CI 成功且类别、提交均匹配后自动触发 Jenkins CD Pipeline。
5. 中台向 `common-cd/buildWithParameters` 以 Basic 认证提交七个表单参数：`APP_NAME`、`IMAGE_TAG`、`HARBOR_HOST`、`HARBOR_PROJECT`、`NAMESPACE`、`REPLICAS`、`CONTAINER_PORT`。记录本次参数与 queue URL，持续查询 executable/build 直到任务结束；只有 `SUCCESS` 且 Jenkins 实际参数匹配才进入网关阶段。
6. Jenkins CD 成功并核验参数后，AI 中台分别发布路由并把对应构建置为 `PUBLISHED`。页面使用 `/<系统标识>/`，API 使用 `/<系统标识>/api/`。后端路由优先，剥离系统前缀后保留 `/api/`。
7. Agent 用 `wait` 每 5 秒查询 `/api/platform/builds/<buildId>`，只有 CI、CD 和网关都成功时才向用户报告发布成功。

CI/CD 请求参数、HTTP 响应、queue/build 地址、查询结果与异常保存在构建记录中，Jenkins 任务链接供查看 Console Output。凭据仅用于请求认证，不作为构建参数或 URL 查询参数保存。部署就绪检查由 CD Pipeline 执行，中台以其最终结果为准。

构建归属采用 `systemId + appId`，每次构建分配独立 `buildId`。中台校验登记应用、构建、仓库与 CI 请求的一致性，CD 请求的 APP_NAME 使用 appId，queue/build 地址和参数快照按构建记录关联。应用与构建列表支持 `?systemId=<系统>&appId=<应用>` 筛选，控制台提供对应筛选和前后端应用登记。`appId` 采用 `<systemId>-frontend` 或 `<systemId>-backend` 的全局唯一命名。

## 本地启动

先准备 Node.js 20+、JDK 21、Maven 3.9+ 和 PostgreSQL。配置 `PLATFORM_TOKEN`、`JENKINS_URL`、`JENKINS_CD_URL`、`JENKINS_USERNAME`、`JENKINS_API_TOKEN`，启动平台 API、网关和前端。Agent 运行环境配置 `PLATFORM_API_URL` 和 `PLATFORM_TOKEN`。Gitee token 保存在用户电脑 `~/.config/aoker/credentials.json` 的 `giteeToken` 字段，该文件仅当前用户可读写，不放进仓库或日志。默认端口：平台 API `8080`、网关 `8081`、前端 `5173`；8080 被 Jenkins 占用时设置 `SERVER_PORT=8082`，前端默认代理到 8082。

Jenkins 使用参数化构建接口 `http://124.222.172.18:8080/job/common-ci/buildWithParameters`。`JENKINS_USERNAME` 是 Jenkins 用户名，`JENKINS_API_TOKEN` 是该用户的 API Token；中台对构建触发及 queue/build 状态查询都发送 Basic 认证，以 URL 编码表单传递 `GIT_URL`、`GIT_BRANCH`、`GIT_COMMIT`、`APP_NAME`、`IMAGE_TAG`、`PROJECT_TYPE`。旧环境变量 `JENKINS_TOKEN` 可作为用户 API Token 的兼容别名，原先的任务触发 token 不再适用。凭据仅通过运行环境或 Kubernetes Secret 提供。修改 Pipeline 脚本新增参数后，还需确保任务的参数化配置已注册 `PROJECT_TYPE`；未注册时中台会阻止触发，避免 Jenkins 丢弃参数后使用 `backend` 默认值。

在仓库根目录构建全部后端模块（platform-api、gateway）：

```bash
mvn clean verify
```

Maven 没有 `build` 生命周期阶段，不能使用 `mvn clean build`；只需编译、测试和打包时可使用 `mvn clean package`。各服务的 JAR 输出到对应模块的 `target/` 目录。

以下启动命令分别在独立终端中从仓库根目录执行：

```bash
cd ai-center-web && npm install && npm run dev
mvn -pl platform-api spring-boot:run
mvn -pl gateway spring-boot:run
```

在仓库根目录运行 `mvn test` 可执行平台回归测试，覆盖系统与应用归属校验、查询筛选、身份更新保护、独立部署入参、Jenkins CD 排队/运行/失败/重试和路由发布。

后端 Dockerfile 只复制各自已打包的 JAR 并启动 Java 服务。先在仓库根目录执行 `mvn clean package -DskipTests`，再用各服务目录作为构建上下文。以下命令从仓库根目录执行：

```bash
docker build -f platform-api/Dockerfile -t aoker-platform-api:ci platform-api
docker build -f gateway/Dockerfile -t aoker-gateway:ci gateway
docker build -f ai-center-web/Dockerfile -t aoker-ai-center-web:ci ai-center-web
```

Jenkins 的 `script returned exit code 1` 仅表示脚本执行失败，定位时查看该构建 Console Output 中失败命令及其前面的首条错误；本地 Maven 构建通过只验证编译、测试和打包，镜像构建、推送等 CI 步骤需分别核对。

## Jenkins CD 参数

`JENKINS_CD_URL` 默认 `http://124.222.172.18:8080/job/common-cd/buildWithParameters`，CI 与 CD 共用 `JENKINS_USERNAME` 和 `JENKINS_API_TOKEN` 的 Basic 认证。部署期间的 Kubernetes 凭据、资源创建和 rollout 就绪检查由该 Pipeline 管理，Agent 和平台 API 无需 kubeconfig、Helm 或 kubectl。CD Pipeline 应在资源部署成功且 rollout 就绪后才返回 SUCCESS。

## AI 能力工作区

控制台左侧的模型服务、AI 应用、知识库、工具中心、评测与观测和调用记录组成首版 AI 服务工作区。

- 模型服务登记 OpenAI 兼容 API 根地址、模型名、模型类型和密钥环境变量名。platform-api 通过 `POST /api/ai/chat/completions` 转发对话请求，`POST /api/ai/apps/{appId}/chat` 按 AI 应用配置执行 Prompt，并对绑定的知识库做向量检索增强。
- AI 应用保存 system Prompt、chat 模型和知识库绑定。每次模型、Prompt、工具或知识库绑定变更都会生成 `prompt_versions` 记录。
- 知识库接受文本内容，按约 900 字符切分后调用 embedding 模型生成向量。`POST /api/ai/knowledge/{knowledgeId}/search` 返回相似度最高的文档片段。
- 工具中心登记 HTTP POST 工具，调用入口为 `POST /api/ai/tools/{toolId}/invoke`。为降低 SSRF 风险，目标域名必须加入 `AI_TOOL_ALLOWED_HOSTS`。
- 选择评测应用后，每批可运行 1 至 50 条独立样例，逐条查看输出、失败记录并人工评分。调用记录按模型登记的每百万 token 美元价格与上游 usage 估算成本。每日 token 限额按 UTC 日期检查，属于估算性限制，并发请求或上游用量缺失可能造成超额。

模型凭据通过 `secretEnv` 字段引用服务端变量，例如 `OPENAI_API_KEY`。变量值只配置在 platform-api 运行环境或 Kubernetes Secret 中。所有模型上游域名必须加入逗号分隔的 `AI_MODEL_ALLOWED_HOSTS`，工具目标域名使用 `AI_TOOL_ALLOWED_HOSTS`。两项允许列表默认为空，未配置时请求会被拒绝。示例模型记录如下：

```json
{
  "id": "team-chat",
  "name": "团队对话模型",
  "provider": "OpenAI-compatible",
  "modelName": "provider-model-name",
  "modelType": "chat",
  "baseUrl": "https://api.example.com/v1",
  "secretEnv": "TEAM_MODEL_API_KEY",
  "status": "HEALTHY"
}
```

### 登录和调用

平台 API 和网关默认可配置相同的 `PLATFORM_TOKEN`，网关用它读取该令牌租户的已发布路由。多租户时应另配专供网关使用的 `PLATFORM_ROUTE_TOKEN`，详见下文。未配置平台令牌时管理接口返回 503。浏览器登录后仅保存 HttpOnly、SameSite Strict 的会话 ID，服务端会话最长 8 小时，退出时失效。多实例部署需要会话保持或共享会话存储。脚本调用管理接口使用 `Authorization: Bearer <PLATFORM_TOKEN>`。请启用 HTTPS，反向代理终止 TLS 时设置 `SERVER_SERVLET_SESSION_COOKIE_SECURE=true`。

在「AI 应用」中配置模型并在线调试，检查 Prompt 历史后发布。选择「生成密钥」并立即复制到调用方的密钥存储。密钥只展示一次，服务端保存摘要、前缀和签发时间。轮换后旧密钥立即失效，撤回发布会停止外部调用。应用调用方仅需本应用的 Key，请勿分发管理员令牌。

```bash
curl -X POST "$PLATFORM_API_URL/v1/apps/$APP_ID/chat" \
  -H "Authorization: Bearer $APP_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"message":"请介绍接入步骤"}'
```

工具默认停用。只有明确允许 AI 调用、已启用且已绑定的工具才会提供给模型。参数使用 object Schema，检查顶层必填字段、属性类型和 additionalProperties。需要审批的工具调用会进入管理员审批队列，管理员批准后由平台执行并记录结果。

知识库支持 TXT 和 Markdown 文本导入，向量保存在 JSONB 中，适合小规模试点。专业向量数据库和异步索引按当前迭代范围暂缓。平台已有管理员、编辑和只读角色、租户数据范围、流式输出及模型辅助自动评分，仍需结合实际部署做身份系统和供应商联调。

### 应用交付参数

| Jenkins 参数 | 来源和缺省值 |
| --- | --- |
| APP_NAME | 当前组件 appId，与 CI 镜像名一致 |
| IMAGE_TAG | 已通过 CI 的镜像 tag |
| HARBOR_HOST | 应用 harborHost，或环境 HARBOR_HOST，默认 124.222.172.18:80 |
| HARBOR_PROJECT | 应用 harborProject，或环境 HARBOR_PROJECT，默认 library |
| NAMESPACE | 应用 namespace，或 CD_NAMESPACE，默认 default |
| REPLICAS | 应用 replicas，或 CD_REPLICAS，默认 1 |
| CONTAINER_PORT | 应用 containerPort，缺省前端 CD_FRONTEND_PORT=80，后端 CD_BACKEND_PORT=8080 |

这些配置可在“全部应用 → 部署配置”或应用登记/更新接口中维护，新构建继承应用配置；构建接管后参数受保护。首次 CD 提交保存参数快照，重试复用同一快照。CI 推送镜像的 registry/project 必须与 Harbor 配置一致。

网关目标为 `http://<APP_NAME>.<NAMESPACE>.svc:<Service端口>`，要求 Pipeline 创建同名 Service。默认 Service 端口与 CONTAINER_PORT 相同；若 Pipeline 固定使用 80，设置 `CD_SERVICE_PORT=80`，或在应用上设置 `servicePort=80`。Service 端口只供网关使用，不额外发送给七参数 CD 接口。构建详情展示完整 CD 参数、排队地址、执行地址和结果。

## 后端发布到 Kubernetes

根目录的 `pom.xml` 管理 platform-api、gateway 两个模块，各自构建镜像并运行在独立的 Deployment 和 Service 中。

```bash
export REGISTRY_PREFIX=harbor.example.com/aoker
export IMAGE_TAG="$(git rev-parse HEAD)"
export PUSH_IMAGES=true
bash ci/build-backend-images.sh
```

在 Jenkins 中为本仓库使用 `Jenkinsfile.backend`，填写镜像仓库及凭据；该流水线校验全部模块并构建推送两个中台镜像。集群安装和升级由现有平台运维发布流程负责，本仓库不再携带 Helm chart 或 kubeconfig 部署步骤。它与业务应用使用的 `common-ci`、`common-cd` 分开。

## 分发 Skill

将 `skills/build-system/` 目录整体提供给用户的 LLM。 Agent 根据业务自动命名系统；首个组件执行 `start --component backend` 时可省略系统标识、名称、仓库地址与所有 Kubernetes 参数。脚本自动生成 systemId 和 PathPrefix，通过 Gitee API 创建私有仓库并设置 origin；前端复用返回的 systemId。负责人和部门有默认值。用户端只生成代码、Dockerfile、自检、推送和上报，集群部署参数及路由名称由中台管理，不向业务用户询问。当前平台 API 默认地址为 `http://124.222.172.18:8082`，可通过运行环境覆盖。首次登记时脚本会将 `appId`、共同的 `systemId` 和当前仓库的 `component` 写入各自根目录的 `.aoker/app.json`，随代码提交。前后端的应用标识分别为 `<systemId>-frontend`、`<systemId>-backend`。维护时在对应仓库运行 `start --existing`，创建该组件的新构建。每个仓库提交代码并保持工作区干净后，分别执行实际自检，完成 AI 阶段及 TODO，推送同一 commit 并上报推送完成日志，然后等待中台状态。以下命令在应用仓库根目录执行。

```bash
WORKFLOW=.trae/skills/system-build/scripts/platform_workflow.py
python "$WORKFLOW" check --build-id "$BUILD_ID" -- npm run build
# 按仓库技术栈完成自检、AI 阶段与 TODO 后，推送同一个 commit 再上报
python "$WORKFLOW" pushed --build-id "$BUILD_ID" --commit "$COMMIT_SHA" \
  --message "代码已推送到远程仓库"
python "$WORKFLOW" wait --build-id "$BUILD_ID" --interval-seconds 5
```

旧版单仓库绑定仍可使用，新版脚本通过 pushed 交接并用 wait 等待中台发布，旧 deploy 命令兼容为推送完成上报。初次交付完整系统需前后端各自 CI、CD、网关发布成功并完成联调。


## 中台失败重试

构建记录列表显示当前阶段的发布操作，展开详情可查看“执行 CI → 执行 CD → 发布网关”三个顺序按钮。推送后的自动推进保持不变，也可通过按钮立即手动触发当前阶段，控制台调用 `POST /api/platform/builds/<buildId>/stages/CI`、`/stages/CD` 或 `/stages/GATEWAY`。CD 必须等待 CI 成功及 commit 核验，网关发布必须等待 Jenkins CD 成功及参数核验；已执行的阶段不会重复提交。兼容旧版 Agent 仅上报 `gitee-push=SUCCESS` 的记录：当所有 AI 阶段、TODO 与提交自检证据齐全时，中台接管并生成 CI 交接状态；已有记录也可直接点击“执行 CI”，无需再次让 Agent 推送。仓库地址本身不能证明本次构建已推送。失败阶段显示对应的重试按钮，复用现有重试记录与校验。兼容接口 `POST /api/platform/builds/<buildId>/retry` 继续保留。CI 失败重新执行 CI，CD 失败复用已通过 CI 的镜像，网关失败继续发布已部署的服务。重试沿用原 buildId、commit 和镜像 tag，历史尝试保留在 pipelineAttempts 中。执行中和已完成的构建拒绝重复重试，开发、自检等 CI 前的失败需修复代码后创建新构建。

推送完成上报为 `POST /api/cicd/builds/<buildId>/pushed`，重复上报相同上下文会返回已有状态。后台依据持久化状态依次处理 `CI_PENDING`、`CI_QUEUED`、`CI_RUNNING`、`CD_QUEUED`、`CD_RUNNING`、`GATEWAY_QUEUED`，完成后为 `PUBLISHED`。失败状态为 `CI_FAILED`、`CD_FAILED`、`GATEWAY_FAILED`。CD 每次重试生成独立 attemptId，清除旧 queue/build 地址并保留历史；Jenkins CD 排队时顶层仍为 CD_QUEUED，cd.status=QUEUED，轮询不会重复提交任务。旧版 CD_RUNNING 记录缺少 Jenkins 任务时会提示重试 CD；已发布历史与路由保留。

## 压缩上下文与新会话

`start` 会在前后端仓库分别安装 `AGENTS.md`、`.trae/rules/aoker.md`、完整的 `.trae/skills/system-build/`、`.trae/hooks.json` 和 `.aoker/policy.json`。规则文件、Skill、Hook 和应用绑定随 Git 提交。安装过程保留原有 AGENTS 内容和其他 Hook，可重复执行。会话数据位于已忽略的 `.aoker/local/`。

Trae 中启用项目 Hook 并将项目目录设为可信。项目规则设置 `alwaysApply: true`，会在后续项目对话中引导加载 Skill。Hook 在新会话、每轮输入和每次工具调用前后重新注入规则及中台状态。使用 AGENTS 导入时需开启 Trae 对应设置。现有应用仓库可通过分发包补装。

```bash
python /path/to/skills/build-system/scripts/platform_workflow.py install --project-dir /path/to/application
cd /path/to/application
python .trae/skills/system-build/scripts/platform_workflow.py resume --project-dir .
```

`resume` 从中台核验应用身份、仓库和分支，恢复构建、阶段、TODO 与 CI/CD 状态。传入 Hook 注入的 `--session-id` 可在同一仓库保存不同对话的任务关联。当前分支有多个活动构建时，通过 `--build-id` 选择当前任务。用户要求完成发布时附加 `--delivery-required`，Stop Hook 在构建执行中要求继续，最多阻断三次。用户暂停或调整任务范围时通过 `--delivery-optional` 更新完成条件。

平台记录 `skillVersion` 和 `workflowPolicyVersion`。CI 入口独立检查必需阶段、TODO、与提交绑定的命令检查结果，提交后的源码信息及流水线状态受服务端保护。发布需要中台查询到 Jenkins CD 成功且部署参数匹配。客户端上报的本地检查供流程核验，CI 构建结果及实际 commit 由平台直接查询 Jenkins 获取。

Trae 适配依据其官方规则、Skill 与 Hook 配置文档，实际行为还取决于客户端版本、目录信任和 Hook 设置。可运行 `python -m unittest discover -s skills/build-system/tests -v` 验证安装、会话恢复、逐次注入、发布停止条件与检查命令行为。

### 角色与治理

可单独配置 `PLATFORM_EDITOR_TOKEN` 和 `PLATFORM_VIEWER_TOKEN`。管理员可以管理所有平台资源，编辑角色仅能写入 AI 工作区资源，只读角色只能读取。会话状态返回当前角色。审批队列及审批执行仅限管理员。

在 `AI 应用` 配置中可绑定 MCP 服务。当前支持 MCP 2025-11-25 Streamable HTTP JSON-RPC `tools/list` 和 `tools/call`，需配置 `AI_MCP_ALLOWED_HOSTS`，MCP 凭据从服务端环境变量读取。其它传输类型和 OAuth 授权暂未支持。

评测支持独立评测模型按 1–5 分返回 JSON 评分和理由，同时保留人工复核。自动评分是模型裁判结果，需要抽样复核，不能作为无误差的计量标准。工具设置为需要审批时，模型不能直接执行，调用会进入管理员审批队列，管理员批准后由平台即时执行。

每日 token 限额使用数据库原子预留避免并发请求绕过，并在请求结束后按上游实际 usage 结算；供应商不返回 usage 时使用文本长度估算。流式接口端点为 `/v1/apps/{appId}/chat/stream`，返回 SSE。调试工作区也使用增量流式展示。

虽然现在提供了管理员、编辑和只读令牌角色及按令牌配置的基础租户隔离，首版仍采用环境令牌，不包含外部身份提供商接入、用户目录和组织级审计合规。生产部署还需要按组织的身份系统补接 OIDC/SAML 和租户授权策略。

租户隔离可通过 `PLATFORM_TENANT_TOKENS` 按环境注入每租户令牌、角色和 tenantId，例如 `{"team-a-admin":{"tenantId":"team-a","role":"PLATFORM_ADMIN"},"team-a-editor":{"tenantId":"team-a","role":"PLATFORM_EDITOR"},"team-b-viewer":{"tenantId":"team-b","role":"PLATFORM_VIEWER"}}`。租户令牌在服务端解析，平台记录在写入时自动带 tenantId，列表、单条读取、更新和删除按会话租户检查。旧记录缺少 tenantId 时归属 `default` 租户。原 `PLATFORM_TOKEN`、`PLATFORM_EDITOR_TOKEN` 和 `PLATFORM_VIEWER_TOKEN` 归属 `PLATFORM_TENANT_ID`，默认为 `default`。不要把环境令牌 JSON 提交到代码仓库。

API 应用密钥的记录也带租户归属，公开聊天入口执行时按该应用的 tenantId 恢复数据隔离上下文。流式响应在异步写出线程中恢复同一租户上下文。配额账本以应用 ID 和 UTC 日期为主键，并以每日配置上限限制预留与结算。

网关路由同样带有 tenantId，控制台查询、保存和发布均按当前租户约束。网关数据面需要读取所有租户的已发布路由，请为 platform-api 和 gateway 配置相同的独立 `PLATFORM_ROUTE_TOKEN`。该令牌仅供网关调用 `/api/gateway/routes/published`，不要发给控制台用户。未配置时 gateway 会回退到 `PLATFORM_TOKEN`，此时它只能拉取该令牌所属租户的路由。
