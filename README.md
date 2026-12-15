# AI 中台

AI 中台负责记录应用构建生命周期，并在代码推送后自动触发 Jenkins CI、deploy-server Helm CD 和网关发布。用户电脑上的 Agent 只负责生成代码、自检、推送 Gitee、上报日志和轮询构建状态。

## 项目结构

```text
frontend/                         React + TypeScript + Vite 控制台
backend/platform-api/             平台 API、CI/CD 编排、构建日志和网关控制面
backend/deploy-server/            Helm 发布、健康检查、回滚和回调日志
backend/gateway/                  Spring Cloud Gateway 数据面
skills/build-system/              分发给用户的新建与维护 Skill
workflow/                         兼容旧分发路径，内容与 skills/build-system 同步
```

## CI/CD 链路

1. Agent 调用 `start` 创建构建记录，在本地完成代码生成、自检和 Gitee 推送。
2. Agent 调用 `deploy`，AI 中台向 Jenkins 发起远程构建请求。
3. 新建静态前端应用时，Skill 默认使用根目录 Dockerfile 将页面产物和后端打入同一镜像。Jenkins 请求固定使用 `http://124.222.172.18:8080/job/common-ci/build?token=yanghuan`，JSON 参数为 `GIT_URL`、`GIT_BRANCH`、`APP_NAME`、`IMAGE_TAG`。
4. AI 中台定时查询 Jenkins queue/build 状态。CI 成功后自动调用 deploy-server。
5. deploy-server 执行 `helm upgrade --install`，回传命令入参、出参、退出码、耗时和健康检查结果。失败时按当前状态自动重试，最多 3 次。
6. CD 健康检查通过后，AI 中台发布网关路由并把构建置为 `PUBLISHED`。
7. Agent 用 `wait` 每 10 秒查询 `/api/platform/builds`，只有 CI、CD 和网关都成功时才向用户报告发布成功。

每次外部接口调用都会写入构建日志。日志保留时间、阶段、请求入参、HTTP 状态、响应体、命令输出、退出码和异常，凭证字段会脱敏。

## 本地启动

先准备 Node.js 20+、JDK 21、Maven 3.9+、PostgreSQL 和 Helm。设置 `PLATFORM_TOKEN`、`JENKINS_URL`、`JENKINS_TOKEN`、`DEPLOY_SERVER_URL` 后启动平台 API、deploy-server、网关和前端。默认端口为平台 API `8080`、deploy-server `8091`、网关 `8081`、前端 `5173`。

```bash
cd frontend && npm install && npm run dev
cd backend && mvn -pl platform-api spring-boot:run
cd backend && mvn -pl deploy-server spring-boot:run
```

在 `backend/` 运行 `mvn test` 可执行平台的 Helm 回调回归测试，覆盖回调重放、发布失败时保留现有路由和发布成功后更新应用版本。

## 分发 Skill

将 `skills/build-system/` 目录整体提供给用户的 LLM。首次登记时脚本会将 `appId` 写入应用仓库根目录的 `.aoker/app.json`，随代码提交。维护时在该仓库运行 `start --existing`，复用应用标识并创建本次的 `buildId`。用户完成代码推送后，使用：

```bash
python scripts/platform_workflow.py deploy --build-id "$BUILD_ID" \
  --repository-url "$GIT_URL" --branch "$GIT_BRANCH" \
  --commit "$COMMIT_SHA" --image-tag "$IMAGE_TAG"
python scripts/platform_workflow.py wait --build-id "$BUILD_ID" --interval-seconds 10
```

`workflow/` 保留为兼容路径。用户不需要直接访问 Jenkins、Helm、Kubernetes 或 deploy-server。
