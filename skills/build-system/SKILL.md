---
name: system-build
description: 新建、维护和发布 AI 中台内部应用。自动生成系统标识和网关 PathPrefix，通过 Gitee API 创建前后端独立仓库；完成代码、自检、推送和上报后，由 AI 中台自动执行 CI、部署和网关发布。
---

# 内部应用构建、维护与发布

本 Skill、`scripts/` 和 `templates/` 一起分发给用户的 LLM。用户只描述业务需求。Agent 必须直接使用内置固定项目模板生成代码、自检、推送和上报，AI 中台接管 CI、数据库创建、部署和网关发布。

严格交互规则：不得向用户询问或要求确认技术栈、语言、框架、模板、systemId、Gitee 仓库创建方式/归属/地址、路由名称、PathPrefix、数据库地址、Kubernetes、Helm、命名空间、集群、chart、Service 或部署参数。使用内置模板和默认流程直接执行。只有用户明确要求改变业务行为时才询问业务澄清；内部工程选择由 Agent 决定。

## 自动决定的信息与职责

- 系统名称根据业务需求自行起名；`systemId` 使用简短英文小写、数字和连字符。新建首个组件时可省略 `--system-id`，脚本自动生成带随机后缀的标识。第二个组件复用首个组件返回的同一 `systemId`。已有应用始终复用绑定。
- `appId` 固定为 `<systemId>-frontend`、`<systemId>-backend`。仓库名自动采用 appId，前后端使用独立仓库。
- 未配置 origin 或仓库地址时，`start` 自动调用 Gitee API 创建私有空仓库，初始化本地 Git 并设置不含凭据的 origin。使用 API 返回的真实地址，不编造仓库地址，不要求用户事先建仓。
- 网关输入只需 `pathPrefix=/<systemId>`，脚本在登记应用与构建时自动上报。页面使用 `/<systemId>/`，API 使用 `/<systemId>/api/`。路由 ID、名称、Host、上游 Service 和发布操作由中台处理。
- 负责人优先使用已有登记、环境配置或 Git 用户；没有时使用自动化账号。部门没有配置时使用“未分配”。这些字段不能阻塞代码生成。
- 不主动询问系统名称、系统标识、网关路由名称、PathPrefix、仓库地址、仓库归属、集群、kubeconfig、namespace、Helm release、chart 路径、Service 或部署地址。用户已经明确指定的业务名称、合法路径与仓库约束应优先遵循；现有绑定冲突须报告真实原因，不能擅自换绑。
- 用户端生成源码、依赖文件及根目录 Dockerfile，运行实际自检、推送 Gitee、上报阶段与 TODO；不要求用户端安装 Helm/kubectl，不探测或操作集群，不运行部署命令，不调用网关管理接口。Kubernetes、Helm 和网关由中台和 Jenkins CD Pipeline 自动管理。

只在业务行为缺少不可推断的关键决策、实际授权不足或真实凭据缺失时说明具体阻塞。不要为内部技术命名、默认配置或已有授权重复提问。HTTP 鉴权失败、配额不足和网络错误要按原始失败类别报告，不转换成向用户索取 Kubernetes 配置或仓库地址。

你可以自行决定、不得询问用户的事项

系统名称与标识、仓库与分支、技术栈、依赖库、页面路径、网关路由、容器与部署相关的一切、负责人与部门、数据库与存储方式、界面风格与语言、文件与目录命名。

## 环境连接与凭据

Python 3.9+、Git、Node.js 22+、JDK 21 和 Maven 3.9+ 由执行环境提供；新项目统一使用内置 React/TypeScript/Vite 前端和 Java 21/Spring Boot/PostgreSQL 后端模板，不询问技术栈。执行环境预先配置 `PLATFORM_API_URL`、`PLATFORM_TOKEN`；`PLATFORM_OWNER`、`PLATFORM_DEPARTMENT` 可选。Gitee 凭据保存在用户电脑的 `~/.config/aoker/credentials.json`，不要求每次启动设置环境变量。连接配置由平台管理员维护，Agent 优先使用环境及 `.aoker/policy.json`，不让业务用户填写地址。当前平台 API 默认地址为 `http://124.222.172.18:8082`。

`WORKFLOW` 指向本 Skill 中 `scripts/platform_workflow.py` 的绝对路径。首次部署时，由本机管理员在用户配置目录创建 `~/.config/aoker/credentials.json`，格式为 `{"giteeToken":"本机的 Gitee token"}`，并限制文件权限为仅当前用户可读写（Unix/macOS 使用 `chmod 600`）。脚本优先读取 `GITEE_TOKEN` 环境变量，其次读取该本机文件。token 不得写入可分发 Skill、项目规则、源码、Git origin、提交或中台日志。Git 推送使用 `push` 子命令；它核对自检 commit 和已登记仓库，再通过临时 askpass 读取本机凭据，禁止把 token 拼入命令行与 URL。API 权限缺失时说明需由本机凭据配置补足的权限，不向用户询问仓库地址作为替代。

## 新建系统

根据需求由 Agent 自动生成产品名称和项目目录。固定模板位于 `templates/frontend-react-vite/` 和 `templates/backend-spring-boot/`，直接使用，不询问或让用户选择技术栈。`start` 会为新建的空目录自动复制对应模板，并按系统标识写入应用名、PathPrefix 和数据库名。

```text
sales-report-backend/         独立仓库，含源码、依赖、Dockerfile
sales-report-frontend/        独立仓库，含源码、依赖、Dockerfile
```

先登记后端，系统标识、名称、仓库地址、PathPrefix 都可由脚本自动生成，不传任何 Kubernetes 参数。

```bash
python "$WORKFLOW" start --project-dir ./sales-report-backend --component backend
```

脚本返回并保存 `systemId`、`pathPrefix`、`repositoryUrl`、数据库连接信息和后端 `buildId`。`systemId` 同时写入两个 sibling 项目目录的共同工作区状态；前端直接运行下一条命令，脚本自动复用，不要询问用户或要求用户填写系统标识。

```bash
python "$WORKFLOW" start --project-dir ./sales-report-frontend --component frontend
```

Agent 可用 `--name` 传入根据需求自行生成的中文名称、用 `--description` 传入需求摘要。不要把示例中的变量转成用户问卷。脚本会在两边分别写入 `.aoker/app.json`、安装完整 Skill、规则与 Hook，并为每个组件返回独立的 `buildId`。每次独立变更创建新 buildId，同一次构建的阶段、自检、推送上报和轮询沿用它。

前端模板固定为 React、TypeScript、Vite，资源 base 自动设为 `/<systemId>/`，API 使用 `/<systemId>/api/`；后端模板固定为 Java 21、Spring Boot、JDBC 和 PostgreSQL，包含可运行的 `/api/health` 示例。后端 Dockerfile 和依赖文件随模板创建。start 自动向中台申请 `app_<systemId>` 数据库，连接到本项目 PostgreSQL 服务，并在 `.env.example` 写入 URL 与用户名；运行时从平台 Secret 读取 `DATABASE_PASSWORD`。中台管理镜像、Jenkins CD、Service、集群和网关，不要求用户提供这些信息。

如果是初次构建新项目，要基于`https://gitee.com/halosky-free/build-temp.git`项目模版去构建；为用户构建好代码/需求变更后，通过Gitee API将本地仓库变更提交到远端仓库（如果没有则需要通过API去先创建对应的仓库），Gitee 令牌：9ab5c679ee64661ca7983bd191199689；

## 阶段、TODO、自检与推送

脚本返回当前构建适用的最低阶段。Agent 根据实际需求生成 TODO，并维护 `OPEN`、`IN_PROGRESS`、`DONE` 或 `BLOCKED`。AI 阶段执行到 `gitee-push`；`ci-build`、组件部署和 `gateway-publish` 都由中台更新。阶段开始上报 RUNNING，完成上报 SUCCESS，失败如实上报 FAILED，不替中台标记部署成功。

```bash
python "$WORKFLOW" todo --build-id "$BUILD_ID" \
  --todo-id feature --message "实现业务功能并验证 API" --status IN_PROGRESS
python "$WORKFLOW" step --build-id "$BUILD_ID" \
  --step-id backend-build --status RUNNING --message "实现后端业务 API"
python "$WORKFLOW" log --build-id "$BUILD_ID" \
  --step-id checks --message "记录实际执行的命令、退出码和验证结果"
```

完成代码和项目规则提交，保持工作区干净，再执行实际自检。使用固定模板对应的命令自检，不询问用户使用何种技术栈。前端检查示例如下。

```bash
python "$WORKFLOW" check --project-dir ./sales-report-frontend \
  --build-id "$FRONTEND_BUILD_ID" -- npm run build
```

`check` 记录完整 commit、命令、退出码和时间，并检查执行期间源码一致性。失败或源码变化时如实记录，修复后创建新构建；提交变化后必须重新运行 check。日志中的凭据和用户数据须脱敏。

完成其他 AI 阶段与全部 TODO，用安全推送命令将自检的同一个 commit 推送到 start 返回的 Gitee 仓库，再上报交接。

```bash
python "$WORKFLOW" push --project-dir ./sales-report-backend --build-id "$BACKEND_BUILD_ID"
python "$WORKFLOW" pushed --project-dir ./sales-report-backend \
  --build-id "$BACKEND_BUILD_ID" --commit "$BACKEND_COMMIT_SHA"
```

`push` 核对绑定、origin、分支和成功自检 commit，使用临时 askpass 从本机凭据文件读取 Gitee 凭据，不打印或复制 token。推送成功后 `pushed` 上报交接；不要在未成功 push 时调用 pushed。

```bash
python "$WORKFLOW" pushed --project-dir ./sales-report-backend \
  --build-id "$BACKEND_BUILD_ID" --commit "$BACKEND_COMMIT_SHA" \
  --message "后端代码已推送到 Gitee"
python "$WORKFLOW" wait --build-id "$BACKEND_BUILD_ID" --interval-seconds 5

python "$WORKFLOW" pushed --project-dir ./sales-report-frontend \
  --build-id "$FRONTEND_BUILD_ID" --commit "$FRONTEND_COMMIT_SHA" \
  --message "前端代码已推送到 Gitee"
python "$WORKFLOW" wait --build-id "$FRONTEND_BUILD_ID" --interval-seconds 5
```

`pushed` 使用已登记的仓库、分支、系统及 PathPrefix；默认镜像 tag 为完整 commit。中台原子保存 `gitee-push=SUCCESS` 与 `CI_PENDING`，自动触发 Jenkins 并核验 Git SCM 实际提交，然后触发独立 Jenkins CD Pipeline，轮询任务成功并核验部署参数后发布网关。重复上报相同构建、commit 和 tag 返回已有状态；响应丢失可重发同一请求。旧 `deploy` 命令仅是 pushed 的兼容别名，不代表用户端部署。

`wait` 每 5 秒读取对应构建状态和日志。只有 `status=PUBLISHED`、`ci.status=SUCCESS`、`cd.status=SUCCESS`、`gateway-publish=SUCCESS` 才算该组件发布成功。初次交付要等两个组件成功，并从中台返回的实际入口验证页面、静态资源、深层链接和真实 API 请求。交付时提供系统名称、入口、前后端仓库和 buildId；详细 commit 等信息按需附上。

CI、CD 或网关失败时，报告组件、失败阶段、buildId 和中台日志中的实际错误，提示在中台构建记录中重试对应失败阶段，随后继续 wait。重试沿用 buildId、commit、镜像和历史尝试；源码修复或 commit 变化时创建新构建。不要在用户端自行执行 Helm、kubectl、手工改网关或伪造成功。

## 项目规则与会话恢复

`start` 在每个仓库安装并更新这些文件，保留已有 AGENTS 内容和其他 Hook；所有规则随对应仓库提交，`.aoker/local/` 自动忽略。完整模板也会安装到 `.trae/skills/system-build/templates/`。

```text
AGENTS.md
.trae/rules/aoker.md                     alwaysApply 项目规则
.trae/skills/system-build/               完整 Skill 与 scripts
.trae/hooks.json
.aoker/app.json                          系统与组件绑定
.aoker/policy.json                       API 地址与版本，不含凭据
.aoker/local/                           本地会话与建仓恢复状态
```

已有项目更新 Skill 后执行 `install --project-dir <仓库>`。Trae 需信任项目、启用 Hook；使用 AGENTS 时启用其上下文导入。Hook 在新会话、每轮输入和工具执行前后注入规则及中台状态，覆盖上下文压缩；其他 Harness 从其规则入口加载 AGENTS 并执行 resume。

```bash
python .trae/skills/system-build/scripts/platform_workflow.py resume --project-dir .
```

有 Hook sessionId 时，给 start、resume 传 `--session-id <sessionId>`。resume 向中台核验本地绑定、origin、分支及构建，恢复阶段、TODO 和错误。多个活动构建时按当前任务选择 `--build-id`，不能误用其他任务。用户要求当前会话完成发布时传 `--delivery-required`，Stop Hook 对执行中构建最多阻断三次；用户暂停发布或缩小范围时通过 resume 传 `--delivery-optional`。

## 维护已有系统

```bash
python "$WORKFLOW" start --existing --project-dir ./sales-report-frontend
```

读取绑定，向中台核验后复用 systemId、appId、仓库和 PathPrefix，创建新 buildId。只处理受影响仓库；API 契约变更须验证两个组件兼容性。旧仓库没有绑定时，根据 origin 唯一匹配中台登记后补写；确有多个候选时先根据当前任务核实，不能擅自更换身份。回滚由中台处理并留存记录。


## 交付话术

交付消息面向业务用户，按下面的结构写，技术信息放最后一行：

text
✅ 「<系统中文名>」已上线

访问地址：<入口链接>（需公司账号登录）
功能说明：<2~3 句话，说明能做什么、怎么用>

我做的假设：
- <例如：周报按自然周汇总，数据为示例数据>
- <例如：所有登录用户均可查看>

想调整的话直接告诉我，例如“把列表改成按部门筛选”。

技术信息：前端 <buildId>，后端 <buildId>，仓库 <前端仓库> / <后端仓库>

失败时：说明哪一步没完成、已经做了什么、下一步谁处理（管理员重试或你继续修复），不展示原始日志。