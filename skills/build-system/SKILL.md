---
name: system-build
description: 用户通过自然语言去构建系统，并通过 AI 中台记录完成的构建生命周期。
---

# 内部应用构建

> 将本文件与 `scripts/platform_workflow.py` 一起交给用户安装到其 LLM 工作区。该 Skill 用于从自然语言需求生成内部应用，并通过 AI 中台记录完整构建生命周期、发布地址和网关路由。

## 0. 工作原则

1. 用户用自然语言描述需求，LLM 负责需求澄清、生成应用、测试、推送 Gitee、部署、调用中台并汇报结果。
2. 先在 AI 中台创建应用和初始构建记录，再开始生成或推送代码；记录状态必须先显示为“构建中”。
3. 构建阶段是平台要求的最低阶段骨架；LLM 必须逐项上报状态，可根据项目增加阶段。TODO 是 LLM 结合需求拆解出的项目任务，不是固定阶段清单；创建构建记录时不预置 TODO，LLM 必须通过接口创建并更新实际任务。
4. 只有代码已推送到 Gitee、前后端均完成部署且健康检查通过，才可以标记步骤成功并发布网关路由。
5. 最终在中台构建详情及回复中提供 Gitee 地址、前端地址、后端地址和网关访问入口。任何未实际生成的地址都明确标记为未完成。
6. 对业务用户用简明语言汇报；详细命令和错误保存在中台日志，用户需要时再摘要说明。

## 1. 适用范围与安全边界

适用于内部小应用、报表、查询页、表单和轻量审批。面向外网、处理敏感或核心数据、直连核心数据库、自建登录体系、长期后台任务或超出平台资源限制的需求，先停止并说明原因，不能通过绕过平台限制实现。

不得把密码、令牌、私钥或生产凭证写入代码、日志、命令参数或 Gitee。凭证只能从 LLM 执行环境的安全变量读取。平台 API 地址、网关 Host 和令牌使用环境变量配置。

## 2. 项目约定

脚手架仓库：`https://gitee.com/halosky-free/build-temp.git`。新应用从该仓库开始，既有应用则克隆原仓库并保留原有项目标识。

默认企业技术栈：React + TypeScript + Vite 前端；JDK 21 + Spring Boot + MyBatis 后端；PostgreSQL 数据库。仅在脚手架或用户约束要求时调整技术栈，并在中台日志中说明。

```text
<app-id>/
├── app.yaml
├── frontend/
├── backend/
└── README.md
```

- `app-id` 使用小写字母、数字和连字符；创建后保持稳定。
- `app.yaml` 描述应用名、负责人、部门、用途、资源档位、数据库需求和数据权限。不要添加平台未支持的声明。
- 应用对外通过平台规定的端口提供服务，并实现 `GET /healthz`。
- 当前 Skill 的 Python 上报工具在随附文件 `workflow/scripts/platform_workflow.py`。需要 Python 3.9+，仅使用标准库。
- 示例命令中的 `--owner`、`--department` 必须来自用户提供或平台身份上下文，不能猜测。

## 3. 中台连接配置

执行前从安全环境读取以下变量：

```bash
export PLATFORM_API_URL="https://ai-platform.example.internal"
export PLATFORM_TOKEN="从安全凭证存储读取"
export PLATFORM_PUBLIC_BASE_URL="https://ai-platform.example.internal"
export PLATFORM_GATEWAY_HOST="ai-platform.example.internal"
```

`PLATFORM_TOKEN` 使用 `Authorization: Bearer` 传递。不要把真实令牌写入 Skill、仓库或用户回复。脚本默认 API 地址为本地开发环境 `http://124.222.172.18:8080`；正式使用时必须由平台提供有效地址和令牌。

## 4. 必须遵循的端到端流程

### 阶段 A：澄清、登记和初始化

1. 澄清应用名称、应用标识、负责人、部门、用途、数据来源和预期用户。最多问 3 个必要问题；已明确的信息不要重复问。
2. 评估需求是否符合第 1 节。不能满足边界时停止并向用户说明。
3. 名称和标识确认后，立即在开始任何代码生成前创建中台应用和构建记录：

```bash
python workflow/scripts/platform_workflow.py start \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --description "按区域查看每周销售汇总" --tier small
```

保存命令返回的 `appId` 和 `buildId`，后续每次上报均使用同一个 `buildId`。中台应显示应用“构建中”、初始构建记录、最低阶段骨架和启动日志；TODO 初始为空。读取 `minimumStages` 返回值，将其作为不可省略的最低阶段告知用户并按需补充项目阶段。若创建失败，停止代码构建并先处理 API/权限问题。

开始编码前，LLM 必须根据需求、验收标准、技术栈、数据权限、测试和部署约束整理可执行 TODO，并逐项上报。TODO 标识使用稳定的小写英文 kebab-case，标题清晰具体；不要照抄阶段骨架作为 TODO，也不要添加与项目无关的模板任务。构建中发现的新工作也要新增 TODO。每项开始时更新为 `IN_PROGRESS`，完成后更新为 `DONE`；受阻时更新为 `BLOCKED` 并记录原因。示例：

```bash
python workflow/scripts/platform_workflow.py todo --build-id "$BUILD_ID" --todo-id confirm-report-fields --status OPEN --message "确认周报展示字段与筛选条件"
python workflow/scripts/platform_workflow.py todo --build-id "$BUILD_ID" --todo-id confirm-report-fields --status IN_PROGRESS --message "确认周报展示字段与筛选条件"
python workflow/scripts/platform_workflow.py todo --build-id "$BUILD_ID" --todo-id confirm-report-fields --status DONE --message "确认周报展示字段与筛选条件"
```

`todo` 命令通过平台构建记录接口新增或更新 TODO；不要直接修改数据库或仅在最终回复中列出任务。步骤状态与 TODO 状态相互独立，步骤成功不会自动完成同名 TODO。

### 阶段 B：LLM 构建过程

在每个阶段开始和结束时调用 `step` 更新状态；开始时 `RUNNING`，完成后 `SUCCESS`，失败时 `FAILED`。阶段过程中的关键决策和自检结果调用 `log`，尚未完成或新增的工作调用 `todo`。以下是平台要求始终存在的 LLM/Skill 最低阶段。脚本 `start` 返回完整 `minimumStages`，中台页面也会展示最低阶段；根据项目情况可追加阶段，不得删除或跳过最低阶段：

| 阶段 ID | 标题 |
| --- | --- |
| `requirements` | 需求梳理与方案确认 |
| `repository-create` | 创建代码仓库 |
| `backend-build` | 构建后端应用 |
| `frontend-build` | 构建前端应用 |
| `checks` | 运行自检与测试 |
| `gitee-push` | 推送代码到 Gitee |

例如：

```bash
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id repository-create --status RUNNING --message "正在从内部脚手架创建仓库"
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id repository-create --status SUCCESS --message "仓库已创建并完成初始文件生成"
python workflow/scripts/platform_workflow.py log --build-id "$BUILD_ID" --level INFO --message "需求范围和 app.yaml 必填项已确认"
python workflow/scripts/platform_workflow.py todo --build-id "$BUILD_ID" --todo-id accessibility-review --status OPEN --message "检查键盘操作与页面可访问性"
```

完成仓库准备后，按实际技术栈分别生成后端和前端，并为每阶段持续上报日志。自检至少覆盖前端生产构建、后端编译/测试、`/healthz`、配置字段、密钥扫描和主要功能示例。LLM 构建完成后将代码推送到 Gitee，记录真实仓库 URL、分支和 commit；不要把“本地完成”当作推送成功。

### 阶段 C：部署与平台流水线

当前 Docker MVP 可由 AI 在 Gitee 推送完成后调用平台 Executor 接口部署单个 Dockerfile 应用。该接口会创建构建记录，Executor 异步回传克隆、镜像构建、启动和健康检查日志；健康检查通过后平台自动发布网关路由。Executor MVP 目前面向单容器服务，容器须监听一个端口，默认 `8080`，并提供 `GET /healthz`（可通过 `healthPath` 指定其他健康检查路径）。

```bash
curl -fsS -X POST "$PLATFORM_API_URL/api/executor/jobs" \
  -H "Authorization: Bearer $PLATFORM_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "appId":"sales-weekly-report",
    "appName":"销售周报查询",
    "repositoryUrl":"https://gitee.com/company/sales-weekly-report.git",
    "branch":"main",
    "projectPath":".",
    "dockerfile":"Dockerfile",
    "containerPort":8080,
    "healthPath":"/healthz",
    "gatewayHost":"sales-weekly-report.apps.example.internal",
    "gatewayPath":"/sales-weekly-report",
    "owner":"hong.gildong"
  }'
```

保存响应中的 `buildId`，在构建详情页查看 Executor 持续回传的日志和最终网关访问地址。需要私有 Gitee 仓库时，应先为 Executor 配置只读仓库凭据；不能把令牌放在请求体、仓库 URL 或日志中。Executor 接口目前不替代前文 Python Skill 的 LLM 阶段上报；它负责 Docker 部署及网关阶段。

后端和前端须分别部署，成功后各自调用对应步骤。以下是平台要求始终存在的发布最低阶段；流水线阶段使用 `--phase PIPELINE`，与 LLM 阶段分开展示。配置校验、安全扫描、镜像构建等可作为额外平台阶段上报：

| 阶段 ID | 标题 |
| --- | --- |
| `backend-deploy` | 部署后端应用 |
| `frontend-deploy` | 部署前端应用 |
| `gateway-publish` | 发布网关路由 |

若部署平台提供配置校验、镜像构建、安全扫描或健康检查状态，也要作为平台阶段逐一上报（`step-id` 使用稳定的英文标识，标题用可读中文），不能把所有过程压成一个“部署成功”。后端与前端分别获得真实可访问地址后，记录在构建日志和最终发布命令中。通过 `curl` 或平台健康检查确认其可用，未验证的地址不得作为成功交付。

```bash
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id backend-deploy --phase PIPELINE --status RUNNING --message "正在部署后端"
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id backend-deploy --phase PIPELINE --status SUCCESS --message "后端健康检查通过"
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id frontend-deploy --phase PIPELINE --status SUCCESS --message "前端页面可访问"
```

### 阶段 D：发布网关并完成交付

先调用 `publish`。脚本会检查所有最低阶段（网关发布阶段由发布动作本身完成）均成功，并拒绝仍有未完成的 LLM TODO 的构建；不满足时拒绝发布。通过后会：

1. 在中台把构建置为“发布中”，写入发布日志。
2. 创建 `app-<app-id>` 网关路由，使用路径 `/<app-id>/**` 指向用户系统的前端访问地址，并移除前缀中的 `<app-id>` 再转发，使前端仍按 `/` 运行。
3. 发布该路由并把应用/构建状态设为“已发布”。
4. 保存 Gitee URL、commit、前端地址、后端地址、路由标识和网关入口。
5. 上报网关发布阶段成功并保存实际交付地址。项目任务 TODO 只记录实际工程任务；Gitee 和访问地址保存在交付字段并在最终回复中提供，平台不预置“创建网关”或“回报地址”这类固定 TODO。

```bash
python workflow/scripts/platform_workflow.py publish --build-id "$BUILD_ID" \
  --gitee-url "https://gitee.com/company/sales-weekly-report" \
  --commit "<真实 commit SHA>" --branch main \
  --frontend-url "https://frontend.example.internal" \
  --backend-url "https://backend.example.internal"
```

发布后通过 `https://<PLATFORM_GATEWAY_HOST>/<app-id>/` 验证页面可打开。将脚本输出及实际验证结果反馈用户：项目名、Gitee 仓库、前端地址、后端地址、网关访问入口、发布状态和必要的使用说明。登录及权限由平台网关处理，应用本身不实现登录。

## 5. 失败处理与重试

任何阶段失败时立即上报 `FAILED`、失败摘要和可操作的错误日志，并保留未完成 TODO：

```bash
python workflow/scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id frontend-build --status FAILED --message "TypeScript 编译失败：缺少字段类型"
```

代码、配置或测试问题可以自行修复并重新执行，最多自动重试 3 次；每次修复和重试都要追加日志，不覆盖原始错误。平台权限、配额、仓库权限、网络或平台服务问题停止重试，保留构建失败状态并告知用户联系平台管理员。失败后不得注册/发布网关路由，也不能给出伪造的访问地址。

## 6. 修改已发布项目

先从 Gitee 克隆已有项目，保留其 `app-id`、负责人和部门。使用 `start` 命令的 `--existing` 参数创建关联到已有应用的新构建记录，例如：

```bash
python workflow/scripts/platform_workflow.py start --existing \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营
```

脚本会校验应用、负责人和部门已登记，不会覆盖应用或仓库。按相同的步骤日志、自检、推送、部署和网关验证流程发布新版本。负责人或部门变更须先走平台变更流程。

## 7. 面向用户的最终回复

成功时必须清晰列出以下四项，链接必须来自实际构建/部署结果：

- Gitee 仓库：实际仓库 URL 和 commit
- 前端访问地址：实际部署 URL
- 后端访问地址：实际部署 URL
- 网关访问入口：`PLATFORM_GATEWAY_HOST/<app-id>/` 实际验证 URL

同时简述已完成的后端构建、前端构建、自检和发布状态。失败时只汇报当前阶段、已做的修复/重试次数和下一步，不要把失败流程描述成已发布。
