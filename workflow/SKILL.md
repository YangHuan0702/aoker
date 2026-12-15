---
name: system-build
description: 创建内部应用并把代码交给 AI 中台，由中台自动触发 Jenkins CI、deploy-server Helm CD 和网关发布。
---

# 内部应用构建与发布

本 Skill 与 `scripts/platform_workflow.py` 一起交给用户的 LLM。用户电脑上的 Agent 负责需求澄清、生成代码、自检、提交并推送 Gitee，然后把构建记录交给 AI 中台。CI、CD、Helm 发布、网关切换、失败重试和完整日志由 AI 中台及 deploy-server 自动完成。

## 交互边界

1. 开始编码前调用 `start` 创建应用和构建记录。保存返回的 `buildId`。
2. 按实际工作上报阶段、TODO 和日志。每条日志必须包含阶段、时间、结果和必要的命令摘要。
3. 完成自检后提交代码并推送 Gitee。只有推送成功并拿到真实 commit SHA 后才能进入下一步。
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

脚本使用 Python 3.9+ 标准库。常用命令如下。

```bash
python scripts/platform_workflow.py start \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --description "按区域查看每周销售汇总" \
  --repository-url "https://gitee.com/company/sales-weekly-report.git" \
  --branch main
```

已有应用维护时必须使用 `--existing` 创建新的 `buildId`，保留原应用标识、仓库、负责人和部门。

```bash
python scripts/platform_workflow.py start --existing \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --repository-url "https://gitee.com/company/sales-weekly-report.git" \
  --branch feature/export-csv --commit "<修改前基线 SHA>"
```

## 开发和上报

创建真实 TODO 后逐项更新 `OPEN`、`IN_PROGRESS`、`DONE` 或 `BLOCKED`。阶段开始使用 `RUNNING`，结束使用 `SUCCESS`，失败使用 `FAILED`。每次命令、自检结果、提交 SHA 和推送结果追加 `log`，不覆盖原始错误。

```bash
python scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id checks --status RUNNING --message "运行前端生产构建、后端测试和健康检查"
python scripts/platform_workflow.py log --build-id "$BUILD_ID" --step-id checks --message "npm run build 通过；mvn test 通过；GET /healthz 返回 200"
python scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id checks --status SUCCESS --message "自检完成"
python scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id gitee-push --status SUCCESS --message "已推送 branch=main commit=<完整 SHA>"
```

不要把未推送的本地 commit、猜测的地址或浮动分支当作交付结果。日志中禁止写入令牌、密码、私钥和用户数据。

## 触发 CI 和自动 CD

代码推送后执行：

```bash
python scripts/platform_workflow.py deploy --build-id "$BUILD_ID" \
  --repository-url "$GIT_URL" --branch "$GIT_BRANCH" \
  --commit "$COMMIT_SHA" --image-tag "$IMAGE_TAG"
```

AI 中台会调用 Jenkins Pipeline 远程构建接口：

```text
POST http://124.222.172.18:8080/job/common-ci/build?token=yanghuan
参数 JSON：
{"GIT_URL":"仓库地址","GIT_BRANCH":"分支","APP_NAME":"应用名称","IMAGE_TAG":"镜像tag"}
```

中台保存 Jenkins 请求入参和响应出参，记录 queue URL、build URL、构建编号和每次状态查询。Jenkins CI 成功后，中台自动调用 deploy-server。deploy-server 执行 Helm 发布或回滚，并把每条命令、退出码、耗时、健康检查结果和错误输出回传到同一个 `buildId`。健康检查通过后中台再发布网关路由。CI、CD、网关或回调失败时，中台根据当前状态重试，重试不会覆盖历史日志。

## 轮询和最终交付

```bash
python scripts/platform_workflow.py wait --build-id "$BUILD_ID" --timeout-seconds 1800 --interval-seconds 10
```

Agent 按固定间隔调用 `/api/platform/builds` 获取构建记录，打印新增日志并继续轮询。只有状态为 `PUBLISHED`，且 `ci.status=SUCCESS`、`cd.status=SUCCESS`、`gateway-publish=SUCCESS` 时才向用户说发布成功。最终回复提供真实的 Gitee 仓库、commit、部署分支、镜像 tag、网关入口和构建 ID。失败时说明失败阶段、重试次数和仍需处理的事项。

## 回滚

回滚由 AI 中台调用 deploy-server 的 Helm rollback 接口完成。Agent 不直接执行 Helm。回滚必须创建新的构建记录，记录目标 release、回滚原因、原版本和验证结果。
