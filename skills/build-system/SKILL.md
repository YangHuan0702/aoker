---
name: system-build
description: 新建、维护和发布 AI 中台内部应用。为前后端生成独立 Git 仓库，分别提交构建，通过 Jenkins、Helm 和网关发布，并根据仓库绑定维护已有应用。
---

# 内部应用构建、维护与发布

本 Skill 与 `scripts/platform_workflow.py` 一起交给用户的 LLM。Agent 负责需求梳理、生成代码、自检、推送 Gitee 和上报 CI 前的日志。代码推送完成后，通过 pushed 上报 commit 及推送日志，随后每 5 秒查询对应构建记录。AI 中台自动接管 Jenkins CI、deploy-server Helm CD 和网关发布，并在构建记录中提供失败步骤重试操作。

## 项目规则与会话恢复

`start` 自动为当前仓库安装以下文件，前后端仓库分别随代码提交。已有仓库可执行 `install --project-dir <仓库>` 安装或更新。

```text
AGENTS.md                                      保留原文并维护 Aoker 区块
.trae/rules/aoker.md                            alwaysApply 项目规则
.trae/skills/system-build/SKILL.md               仓库内完整 Skill
.trae/skills/system-build/scripts/               上报脚本与 Hook 适配器
.trae/hooks.json                                合并项目已有 Hook
.aoker/app.json                                 系统与组件绑定
.aoker/policy.json                              API 地址与工作流版本
.aoker/local/                                   已忽略的会话状态和工具执行观察
```

在 Trae 中将项目设为可信目录并启用项目 Hook。复用 `AGENTS.md` 时开启“将 AGENTS.md 包含在上下文中”。用户在新对话中直接提出项目任务即可由始终生效的规则引导加载本 Skill。Hook 在 SessionStart、UserPromptSubmit、PreToolUse、PostToolUse 中重新注入规则、会话标识和中台状态，覆盖同一轮执行期间压缩上下文后继续调用工具的情况。其他 Harness 通过其项目规则入口加载 `AGENTS.md`，并在恢复任务时执行下面的命令。

```bash
python .trae/skills/system-build/scripts/platform_workflow.py resume --project-dir .
```

Hook 提供 `sessionId` 时，给 `start`、`resume` 传入 `--session-id <sessionId>`。`resume` 校验本地绑定、Git origin、当前分支和中台登记，恢复对应构建的阶段、TODO、CI/CD 状态与错误。新会话在当前分支只有一个活动构建时自动关联，存在多个时根据当前任务指定 `--build-id`。本地会话文件中的 buildId 每次都向中台核验。查询完整历史使用对应的 buildId。

用户明确要求当前任务完成发布时，使用 `resume --session-id <sessionId> --build-id <buildId> --delivery-required`，或在 `start` 时传入相同会话与完成条件。Stop Hook 对仍在执行的发布任务要求继续处理，最多阻断 3 次。CI、CD 或网关失败时，报告实际错误及 buildId，引导用户在中台构建记录中重试失败步骤，之后继续 wait。用户暂停发布或缩小任务范围时执行 `resume --session-id <sessionId> --delivery-optional`。PostToolUse 仅在本地保存工具名称、调用 ID、时间和可获取的退出码，阶段与 TODO 根据实际工作结果上报。

环境中配置 `PLATFORM_TOKEN`，仓库内的连接文件仅保存 API 地址与版本。新会话中的脚本会读取项目 API 配置。Skill 版本与工作流策略版本随构建上报，中台检查策略兼容性。项目规则与 Hook 的运行依赖 Harness 的支持、目录信任和启用状态，中台在提交 CI 与发布时独立执行校验。

## 前后端独立仓库模板

新建系统采用前后端分离。前端和后端各自拥有 Git 仓库、根目录 Dockerfile、依赖文件和部署配置，各自推送 Gitee 并向中台提交构建。生成代码时按实际技术栈完善以下结构。

```text
sales-weekly-report-frontend/      独立 Git 仓库
  .aoker/app.json
  AGENTS.md
  .trae/
  Dockerfile                     构建前端并运行静态文件服务或 SSR 服务
  deploy/helm/                   前端镜像的部署配置
  package.json
  src/

sales-weekly-report-backend/       独立 Git 仓库
  .aoker/app.json
  AGENTS.md
  .trae/
  Dockerfile                     构建并运行后端 API
  deploy/helm/                   后端镜像的部署配置
  <后端依赖文件和源码目录>
```

两个仓库共用 `systemId`，各自的 `appId` 固定为 `<systemId>-frontend` 和 `<systemId>-backend`。中台分别登记两个应用及其构建历史，每个仓库有自己的 `buildId`、commit、镜像 tag 和 Helm release。维护时从该仓库读取 `.aoker/app.json`，例如前端绑定为下面的内容。

```json
{"appId":"sales-weekly-report-frontend","systemId":"sales-weekly-report","component":"frontend"}
```

前端通过 `/<systemId>/` 访问，API 请求使用 `/<systemId>/api/`。网关剥离系统前缀，后端接收 `/api/` 路径。为前端配置相应的资源 base 路径、SPA 回退及 API base URL，前后端使用同一个网关 host。后端 API 路由优先于页面路由。自检覆盖页面、静态资源、深层链接和一个实际 API 请求。

每个仓库的 Dockerfile 使用本仓库根目录作为构建上下文。Helm chart 为该仓库的 `appId` 提供端口 80 的 Service，并通过 `image.tag` 接收本次镜像版本。核对 Jenkins 的镜像仓库配置和 deploy-server 中 chart 的实际可读路径，通过 `start --helm-chart <chart 路径> --namespace <命名空间>` 上报组件部署配置。前后端分别使用各自的镜像仓库和 chart。后端先发布可供前端依赖的 API，再验证前端联调。

## 中台连接

```bash
export PLATFORM_API_URL="https://ai-platform.example.internal"
export PLATFORM_TOKEN="从安全凭据存储读取"
export PLATFORM_PUBLIC_BASE_URL="https://ai-platform.example.internal"
export PLATFORM_GATEWAY_HOST="apps.example.internal"
```

使用 Python 3.9+。`WORKFLOW` 指向已安装 Skill 的 `scripts/platform_workflow.py` 绝对路径。以下命令的目录分别指向用户的独立应用仓库。

## 首次登记与构建

在前端仓库和后端仓库分别执行 `start`。共同传入系统标识，用 `--component` 选择当前仓库角色，脚本自动生成对应的 `appId`。

```bash
python "$WORKFLOW" start --project-dir ./sales-weekly-report-backend \
  --system-id sales-weekly-report --component backend \
  --name "销售周报后端" --owner hong.gildong --department 销售运营 \
  --repository-url "https://gitee.com/company/sales-weekly-report-backend.git" \
  --helm-chart /charts/sales-weekly-report-backend --branch main

python "$WORKFLOW" start --project-dir ./sales-weekly-report-frontend \
  --system-id sales-weekly-report --component frontend \
  --name "销售周报前端" --owner hong.gildong --department 销售运营 \
  --repository-url "https://gitee.com/company/sales-weekly-report-frontend.git" \
  --helm-chart /charts/sales-weekly-report-frontend --branch main
```

示例中的 `/charts/...` 为 deploy-server 侧路径，执行时替换为已配置的实际路径。分别保存返回的 `BACKEND_BUILD_ID` 和 `FRONTEND_BUILD_ID`。脚本在各仓库写入 `.aoker/app.json`，随本仓库的代码提交。前后端仓库地址必须分别登记。每次独立变更创建新的 `buildId`，本次上报、部署和轮询沿用对应 ID。

脚本为各仓库返回实际适用的最低阶段。AI 阶段执行到 `gitee-push`。流水线阶段包含 `ci-build`、当前组件的 `frontend-deploy` 或 `backend-deploy`，以及 `gateway-publish`，均由中台维护。LLM 按需求生成每个构建的 TODO，通过 `todo` 上报并维护 `OPEN`、`IN_PROGRESS`、`DONE` 或 `BLOCKED`。阶段开始上报 `RUNNING`，完成上报 `SUCCESS`，失败上报 `FAILED`。

```bash
python "$WORKFLOW" todo --build-id "$FRONTEND_BUILD_ID" \
  --todo-id report-page --message "实现周报页面并验证 API 联调" --status IN_PROGRESS
python "$WORKFLOW" step --build-id "$FRONTEND_BUILD_ID" \
  --step-id frontend-build --status RUNNING --message "实现前端页面与 API 联调"
python "$WORKFLOW" log --build-id "$FRONTEND_BUILD_ID" \
  --step-id checks --message "记录实际执行的命令、退出码和验证结果"
```

每条日志包含阶段、时间、结果和必要的命令摘要，凭据及用户数据按需脱敏。完成代码变更并提交，保持工作区干净，再使用 `check` 运行实际自检。它自动维护 checks 阶段，记录完整 commit、命令、退出码和时间，并验证执行期间源码一致。命令参数中使用环境变量或凭据存储引用敏感数据。

```bash
python "$WORKFLOW" check --project-dir ./sales-weekly-report-frontend \
  --build-id "$FRONTEND_BUILD_ID" -- npm run build
```

后端按实际技术栈执行相应自检命令。命令失败或执行期间源码变化时，本次构建记录为失败，修复后创建新构建。自检成功后完成项目 TODO 和其他 AI 阶段，再将同一个 commit 推送到远程仓库。随后执行 pushed，上报推送完成日志并由中台原子记录 `gitee-push=SUCCESS` 和待 CI 状态。源码提交发生变化时重新运行 `check`。

## 推送完成后等待中台构建

分别在对应仓库完成实际 git push，再上报推送结果并等待中台状态。

```bash
python "$WORKFLOW" pushed --project-dir ./sales-weekly-report-backend \
  --build-id "$BACKEND_BUILD_ID" --commit "$BACKEND_COMMIT_SHA" \
  --message "后端代码已推送到 Gitee"
python "$WORKFLOW" wait --build-id "$BACKEND_BUILD_ID" --interval-seconds 5

python "$WORKFLOW" pushed --project-dir ./sales-weekly-report-frontend \
  --build-id "$FRONTEND_BUILD_ID" --commit "$FRONTEND_COMMIT_SHA" \
  --message "前端代码已推送到 Gitee"
python "$WORKFLOW" wait --build-id "$FRONTEND_BUILD_ID" --interval-seconds 5
```

pushed 读取本次构建登记的仓库和分支，默认使用完整 commit 作为镜像 tag，可通过 `--image-tag` 指定。本命令调用 `POST /api/cicd/builds/<buildId>/pushed`，将推送日志、commit 和交接状态一起保存到中台。重复上报同一个构建、commit 和镜像 tag 会返回已有状态。响应丢失后可重发同一请求。`deploy` 保留为兼容命令，行为等同 pushed。

中台以 `systemId + appId` 确定组件归属，`buildId` 标识该组件的一次构建。创建构建时服务端从应用登记补全系统与组件，并校验仓库。构建身份在创建后固定，重复 ID 返回 HTTP 409。查询可使用 `GET /api/platform/builds?systemId=<系统>&appId=<应用>`，应用列表支持相同筛选参数。`GET /api/platform/builds/<buildId>` 获取单次构建，也支持这两个参数校验归属。

中台核验 AI 阶段、全部 TODO、自检 commit 和推送信息后，将该记录置为 `CI_PENDING`。即使 Agent 会话退出，中台仍按已保存的记录自动调用 Jenkins、跟踪 CI、调用 Helm CD，并在健康检查通过后发布网关。交接后的阶段、CI/CD 状态及发布结果由中台维护。

Jenkins 公共任务按中台传入的 `GIT_URL`、`GIT_BRANCH`、`GIT_COMMIT`、`APP_NAME`、`IMAGE_TAG` 构建。`APP_NAME` 使用当前仓库的 appId。中台从标准构建 JSON 的 Git SCM lastBuiltRevision.SHA1 核验实际构建提交，并记录请求、响应、queue/build URL 和状态查询日志。deploy-server 使用当前 appId 作为 Helm release 和 Service 名，回传命令、退出码、耗时和健康检查结果。

CI、CD 或网关发布失败时，中台保留失败状态及日志。用户在“构建记录”点击“重试失败步骤”，平台调用 `POST /api/platform/builds/<buildId>/retry`。CI 失败从 CI 重试，CD 失败复用已通过 CI 的镜像，网关失败复用已成功的部署。重试沿用原 buildId、commit 和镜像 tag，保存历史尝试记录，并拒绝执行中和已完成构建的重复重试。源码修复或 commit 变化时创建新的 buildId。


两个组件健康检查通过后，分别发布以下路由。

| 组件 | 网关路径 | Service | 优先级 order | StripPrefix |
| --- | --- | --- | --- | --- |
| 前端 | `/<systemId>/**` | `<systemId>-frontend` | 10 | 1 |
| 后端 | `/<systemId>/api/**` | `<systemId>-backend` | 5 | 1 |

`wait` 默认每 5 秒读取对应构建状态和中台日志。每个组件状态为 `PUBLISHED`，且 `ci.status=SUCCESS`、`cd.status=SUCCESS`、`gateway-publish=SUCCESS` 后，该组件完成发布。初次交付完整系统时验证两个构建都成功，并从统一页面入口实际联调。最终提供系统标识、前后端各自的仓库、appId、buildId、分支、commit、镜像 tag，以及页面和 API 入口。失败时给出对应组件、失败阶段和中台日志中的错误，并提示在中台重试。重试提交后可再次运行同一 buildId 的 wait。

## 维护已有系统

在要修改的仓库中执行下面的命令，脚本读取绑定并向中台核对应用与仓库，复用系统标识和组件角色，记录基线 commit，创建新的 `buildId`。

```bash
python "$WORKFLOW" start --existing --project-dir ./sales-weekly-report-frontend
```

按实际受影响的仓库执行开发、自检、推送、`pushed` 和 `wait`。涉及 API 契约变更时同时验证两个仓库及其版本兼容性。

旧仓库缺少绑定时，脚本用 Git origin 匹配中台登记，唯一匹配后补写绑定。可通过 `start --existing --app-id <中台登记标识>` 恢复已核实的绑定。旧版单仓库绑定继续支持，使用新版脚本创建的构建通过 pushed 交接并通过 wait 等待发布。把已有系统迁移为独立仓库时，为前后端分别登记组件应用，完成两边构建和入口验证后交付新入口。

回滚通过 AI 中台调用 deploy-server 的 Helm rollback，创建新的构建记录并注明系统、组件、目标 release、原因、原版本和验证结果。
