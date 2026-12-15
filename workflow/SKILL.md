---
name: system-build
description: 新建、维护和发布 AI 中台内部应用。根据项目保存的 appId 识别已有应用，支持修复问题、迭代功能并通过 Jenkins 和 Helm 发布新版本。
---

# 内部应用构建、维护与发布

本 Skill 与 `scripts/platform_workflow.py` 一起交给用户的 LLM。用户电脑上的 Agent 负责需求澄清、生成代码、自检、提交并推送 Gitee，然后把构建记录交给 AI 中台。CI、CD、Helm 发布、网关切换、失败重试和完整日志由 AI 中台及 deploy-server 自动完成。

## 交互边界

1. 在用户的应用项目中执行 `start`，按下文识别应用。每次独立变更创建新的 `buildId`，同一次构建的上报、发布和轮询沿用该 ID。
2. 按实际工作上报阶段、TODO 和日志。每条日志必须包含阶段、时间、结果和必要的命令摘要。
3. 完成自检后，将项目绑定文件 `.aoker/app.json` 与代码一起提交并推送 Gitee。只有推送成功并拿到真实 commit SHA 后才能进入下一步。
4. Agent 最后调用 `deploy`，只把仓库地址、分支、应用名和镜像 tag 交给 AI 中台。Agent 不直接调用 Jenkins、Helm、Kubernetes 或网关接口，也不在本地执行 CD。
5. `deploy` 返回后反复调用 `wait`。每次轮询都读取同一个 `buildId` 的状态和新增日志。构建完成、CD 成功且网关发布完成时，才向用户报告系统发布成功。失败时报告失败阶段和中台日志中的错误。
6. 中台必须记录每次外部接口调用的完整入参、HTTP 状态、响应头中的关键标识、响应体和异常。令牌、密码和私钥必须脱敏后记录。

## 中台连接

```bash
export PLATFORM_API_URL="https://ai-platform.example.internal"
export PLATFORM_TOKEN="从安全凭据存储读取"
export PLATFORM_PUBLIC_BASE_URL="https://ai-platform.example.internal"
export PLATFORM_GATEWAY_HOST="apps.example.internal"
```

## 识别项目和开始构建

`appId` 是应用在中台登记的长期标识。项目根目录的 `.aoker/app.json` 保存这个标识，例如 `{"appId":"sales-weekly-report"}`。它随应用仓库分发，换电脑或开启新对话后仍可读取。发布状态、版本和构建历史以中台记录为准。平台令牌通过环境变量提供。

使用 Python 3.9+。以下命令均在**用户的应用仓库**中运行，`WORKFLOW` 指向已安装 Skill 的 `scripts/platform_workflow.py` 绝对路径。从其他目录运行 `start` 或 `deploy` 时加 `--project-dir <应用项目根目录>`。

**维护已有系统**时，先检出要修改的应用及分支，执行：

```bash
python "$WORKFLOW" start --existing
```

脚本读取项目绑定，向中台核对 `appId` 和登记仓库，沿用应用名称、负责人及部门，记录当前分支和修改前的 Git SHA，并返回新的 `buildId`。读取现有代码、测试及最近发布记录后，为本次修复或功能变更制定 TODO。已经开始的同一构建可以用原 `buildId` 继续。

旧仓库尚无绑定文件时，脚本用 Git `origin` 匹配中台的登记仓库，唯一匹配就自动补写。遇到多个候选、仓库未登记或本地标识与中台不符，先核对中台记录。确认已有应用后可运行 `start --existing --app-id <中台登记的标识>`。维护请求查不到记录时，保留现场并向用户确认身份。

**首次新建系统**时，在应用项目目录执行：

```bash
python "$WORKFLOW" start \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --description "按区域查看每周销售汇总" \
  --repository-url "https://gitee.com/company/sales-weekly-report.git" \
  --branch main
```

登记成功后脚本写入 `.aoker/app.json`。保存本次返回的 `buildId`。初建和维护都继续执行下面的自检、代码推送、CI/CD 和发布验证。

## 同仓库前后端的交付约定

新建可编译成静态文件的前端时，默认将 `frontend/` 和 `backend/` 放在同一应用仓库。根目录 Dockerfile 以整个仓库为构建上下文，先生成前端静态资源，再将产物打入后端实际提供静态文件的位置。例如 Spring Boot 项目可在打包 JAR 前把 `dist/` 内容复制到 `src/main/resources/static/`。构建出的镜像使用同一 HTTP 端口提供页面和 API，维护前端或后端时都沿用同一个 `appId`。

自检时从发布入口 `/<appId>/` 验证页面、静态资源和一个实际 API 请求。网关转发时会剥离应用前缀，浏览器请求应保留此前缀。交付时核对 Jenkins 任务使用的构建上下文、镜像仓库和 tag，并确认 deploy-server 能读取对应 chart，chart 提供名为 `appId`、端口为 80 的 Service。

维护已有项目时保留经过验证的打包方式。若前端需要独立服务进程（例如服务端渲染），或双方要求独立发版，先核对 Jenkins 和 chart 对各镜像的构建、版本和服务路由支持。当前平台接口传一个 `IMAGE_TAG`，分别指定前后端版本需要扩展这套接口。

## 开发和上报

创建真实 TODO 后逐项更新 `OPEN`、`IN_PROGRESS`、`DONE` 或 `BLOCKED`。阶段开始使用 `RUNNING`，结束使用 `SUCCESS`，失败使用 `FAILED`。每次命令、自检结果、提交 SHA 和推送结果追加 `log`，不覆盖原始错误。

```bash
python "$WORKFLOW" step --build-id "$BUILD_ID" --step-id checks --status RUNNING --message "运行前端生产构建、后端测试和健康检查"
python "$WORKFLOW" log --build-id "$BUILD_ID" --step-id checks --message "npm run build 通过；mvn test 通过；GET /healthz 返回 200"
python "$WORKFLOW" step --build-id "$BUILD_ID" --step-id checks --status SUCCESS --message "自检完成"
python "$WORKFLOW" step --build-id "$BUILD_ID" --step-id gitee-push --status SUCCESS --message "已推送 branch=main commit=<完整 SHA>"
```

不要把未推送的本地 commit、猜测的地址或浮动分支当作交付结果。日志中禁止写入令牌、密码、私钥和用户数据。

## 触发 CI 和自动 CD

代码推送后执行：

```bash
python "$WORKFLOW" deploy --build-id "$BUILD_ID" \
  --repository-url "$GIT_URL" --branch "$GIT_BRANCH" \
  --commit "$COMMIT_SHA" --image-tag "$IMAGE_TAG"
```

AI 中台会调用 Jenkins Pipeline 远程构建接口：

```text
POST http://124.222.172.18:8080/job/common-ci/build?token=yanghuan
参数 JSON：
{"GIT_URL":"仓库地址","GIT_BRANCH":"分支","APP_NAME":"应用名称","IMAGE_TAG":"整套系统的镜像 tag"}
```

中台保存 Jenkins 请求入参和响应出参，记录 queue URL、build URL、构建编号和每次状态查询。Jenkins CI 成功后，中台自动调用 deploy-server。deploy-server 对这个单镜像 Helm release 执行发布或回滚，并把每条命令、退出码、耗时、健康检查结果和错误输出回传到同一个 `buildId`。健康检查通过后中台再发布网关路由。CI、CD、网关或回调失败时，中台根据当前状态重试，重试不会覆盖历史日志。

## 轮询和最终交付

```bash
python "$WORKFLOW" wait --build-id "$BUILD_ID" --timeout-seconds 1800 --interval-seconds 10
```

Agent 按固定间隔调用 `/api/platform/builds` 获取构建记录，打印新增日志并继续轮询。只有状态为 `PUBLISHED`，且 `ci.status=SUCCESS`、`cd.status=SUCCESS`、`gateway-publish=SUCCESS` 时才向用户说发布成功。最终回复提供真实的 Gitee 仓库、commit、部署分支、镜像 tag、网关入口、应用 `appId` 和本次 `buildId`。失败时说明失败阶段、重试次数和仍需处理的事项。

## 回滚

回滚由 AI 中台调用 deploy-server 的 Helm rollback 接口完成。Agent 不直接执行 Helm。回滚必须创建新的构建记录，记录目标 release、回滚原因、原版本和验证结果。
