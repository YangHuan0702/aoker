# AI 中台

AI 中台负责记录应用构建生命周期，并在代码推送后自动触发 Jenkins CI、deploy-server Helm CD 和网关发布。用户电脑上的 Agent 负责生成代码、自检、推送 Gitee 和上报 CI 前的日志。推送完成后，Agent 每 5 秒查询中台对应构建记录，等待完成状态。

## 项目结构

```text
ai-center-web/                         React + TypeScript + Vite 控制台
platform-api/                          平台 API、CI/CD 编排、构建日志和网关控制面
deploy-server/                         Helm 发布、健康检查、回滚和回调日志
gateway/                               Spring Cloud Gateway 数据面
pom.xml                                三个后端服务共用的 Maven 父工程
deploy/helm/aoker-backend/              三个服务的 Kubernetes Helm chart
Jenkinsfile.backend                    后端校验、镜像构建推送及可选部署
skills/build-system/                   分发给用户的新建与维护 Skill
```

旧 Docker executor 已移除，应用统一由 Jenkins 构建镜像、deploy-server 通过 Helm 发布到 Kubernetes；platform-api 负责状态与网关编排。升级已有环境见 [升级说明](deploy/helm/aoker-backend/README.md#从旧版本升级)。

## CI/CD 链路

1. Agent 自动生成系统名称、systemId 和 PathPrefix，通过 Gitee API 为前后端创建独立私有仓库。首个组件调用 `start --component backend`，后续组件复用返回的 systemId；用户端仅生成代码、自检、推送和上报，中台自动完成 Kubernetes 部署及网关发布。
2. Agent 对两个仓库各自调用 `pushed` 上报推送日志和 commit。AI 中台原子保存交接状态，后台自动向 Jenkins 发起构建，各自追踪 `buildId`、commit、镜像和 Helm release。
3. 每个仓库使用自己的根目录 Dockerfile、依赖文件和 Helm chart。Jenkins JSON 参数为 `GIT_URL`、`GIT_BRANCH`、`GIT_COMMIT`、`APP_NAME`、`IMAGE_TAG`，其中 `APP_NAME` 分别为 `<系统标识>-frontend` 和 `<系统标识>-backend`。
4. Jenkins 公共任务按 `GIT_COMMIT` 检出指定提交，并执行项目构建与检查。AI 中台查询 Jenkins queue/build 状态，从 Git SCM `lastBuiltRevision.SHA1` 核验实际构建的 commit。CI 成功且提交匹配后自动调用 deploy-server。
5. deploy-server 执行 `helm upgrade --install`，回传命令入参、出参、退出码、耗时和健康检查结果。失败时保留记录和日志，由用户在中台构建记录中点击“重试失败步骤”。
6. CD 健康检查通过后，AI 中台分别发布路由并把对应构建置为 `PUBLISHED`。页面使用 `/<系统标识>/`，API 使用 `/<系统标识>/api/`。后端路由优先，剥离系统前缀后保留 `/api/`。
7. Agent 用 `wait` 每 5 秒查询 `/api/platform/builds/<buildId>`，只有 CI、CD 和网关都成功时才向用户报告发布成功。

每次外部接口调用都会写入构建日志。日志保留时间、阶段、请求入参、HTTP 状态、响应体、命令输出、退出码和异常，凭证字段会脱敏。

构建归属采用 `systemId + appId`，每次构建分配独立 `buildId`。中台校验登记应用、构建、仓库与 CI 请求的一致性，部署请求传递系统和应用标识，回调按构建记录关联归属。应用与构建列表支持 `?systemId=<系统>&appId=<应用>` 筛选，控制台提供对应筛选和前后端应用登记。`appId` 采用 `<systemId>-frontend` 或 `<systemId>-backend` 的全局唯一命名。

## 本地启动

先准备 Node.js 20+、JDK 21、Maven 3.9+、PostgreSQL 和 Helm。分别设置不同的 `PLATFORM_TOKEN`、`PLATFORM_CALLBACK_TOKEN`、`DEPLOY_SERVER_TOKEN`，再设置 `JENKINS_URL`、`JENKINS_TOKEN`、`DEPLOY_SERVER_URL` 后启动平台 API、deploy-server、网关和前端。Agent 运行环境配置 `PLATFORM_API_URL` 和 `PLATFORM_TOKEN`。Gitee token 保存在用户电脑 `~/.config/aoker/credentials.json` 的 `giteeToken` 字段，脚本自动读取；该文件权限限为当前用户可读写，不放进可分发 Skill、项目仓库或中台日志。平台 API 与 deploy-server 使用 `DEPLOY_SERVER_TOKEN` 调用部署，deploy-server 使用 `PLATFORM_CALLBACK_TOKEN` 向平台回调。回调凭据与 Agent 凭据相同时平台会拒绝回调。默认端口为平台 API `8080`、deploy-server `8091`、网关 `8081`、前端 `5173`。

在仓库根目录构建全部后端模块（platform-api、gateway、deploy-server）：

```bash
mvn clean verify
```

Maven 没有 `build` 生命周期阶段，不能使用 `mvn clean build`；只需编译、测试和打包时可使用 `mvn clean package`。各服务的 JAR 输出到对应模块的 `target/` 目录。

以下启动命令分别在独立终端中从仓库根目录执行：

```bash
cd ai-center-web && npm install && npm run dev
mvn -pl platform-api spring-boot:run
mvn -pl deploy-server spring-boot:run
mvn -pl gateway spring-boot:run
```

在仓库根目录运行 `mvn test` 可执行平台回归测试，覆盖系统与应用归属校验、查询筛选、身份更新保护、独立部署入参、回调重放和路由发布。

后端 Dockerfile 只复制各自已打包的 JAR 并启动 Java 服务。先在仓库根目录执行 `mvn clean package -DskipTests`，再用各服务目录作为构建上下文；deploy-server 运行时的 Helm 工具由 Kubernetes chart 单独提供，不放在应用镜像里。以下命令从仓库根目录执行：

```bash
docker build -f platform-api/Dockerfile -t aoker-platform-api:ci platform-api
docker build -f gateway/Dockerfile -t aoker-gateway:ci gateway
docker build -f deploy-server/Dockerfile -t aoker-deploy-server:ci deploy-server
docker build -f ai-center-web/Dockerfile -t aoker-ai-center-web:ci ai-center-web
```

Jenkins 的 `script returned exit code 1` 仅表示脚本执行失败，定位时查看该构建 Console Output 中失败命令及其前面的首条错误；本地 Maven 构建通过只验证编译、测试和打包，镜像构建、推送等 CI 步骤需分别核对。

## 后端发布到 Kubernetes

根目录的 `pom.xml` 管理 platform-api、gateway、deploy-server 三个模块，各自构建镜像并运行在独立的 Deployment 和 Service 中。

```bash
export REGISTRY_PREFIX=harbor.example.com/aoker
export IMAGE_TAG="$(git rev-parse HEAD)"
export PUSH_IMAGES=true
bash ci/build-backend-images.sh
```

在 Jenkins 中为本仓库使用 `Jenkinsfile.backend`，填写镜像仓库及凭据；该流水线先校验全部模块，再构建推送三个镜像，可通过 `DEPLOY_TO_K8S` 开启 Helm 发布。它与应用仓库使用的 `common-ci` 是两个任务。

Kubernetes 使用 `deploy/helm/aoker-backend` chart。先配置数据库、Secrets、镜像仓库及应用发布目标命名空间，再安装。详细配置、限制和命令见 [后端部署说明](deploy/helm/aoker-backend/README.md)。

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

在构建记录中点击“重试失败步骤”，控制台调用 `POST /api/platform/builds/<buildId>/retry`。CI 失败重新执行 CI，CD 失败复用已通过 CI 的镜像，网关失败继续发布已部署的服务。重试沿用原 buildId、commit 和镜像 tag，历史尝试保留在 pipelineAttempts 中。执行中和已完成的构建拒绝重复重试，开发、自检等 CI 前的失败需修复代码后创建新构建。

推送完成上报为 `POST /api/cicd/builds/<buildId>/pushed`，重复上报相同上下文会返回已有状态。后台依据持久化状态依次处理 `CI_PENDING`、`CI_QUEUED`、`CI_RUNNING`、`CD_QUEUED`、`CD_RUNNING`、`GATEWAY_QUEUED`，完成后为 `PUBLISHED`。失败状态为 `CI_FAILED`、`CD_FAILED`、`GATEWAY_FAILED`。CD 每次尝试携带独立 attemptId，过期回调会被拒绝。

## 压缩上下文与新会话

`start` 会在前后端仓库分别安装 `AGENTS.md`、`.trae/rules/aoker.md`、完整的 `.trae/skills/system-build/`、`.trae/hooks.json` 和 `.aoker/policy.json`。规则文件、Skill、Hook 和应用绑定随 Git 提交。安装过程保留原有 AGENTS 内容和其他 Hook，可重复执行。会话数据位于已忽略的 `.aoker/local/`。

Trae 中启用项目 Hook 并将项目目录设为可信。项目规则设置 `alwaysApply: true`，会在后续项目对话中引导加载 Skill。Hook 在新会话、每轮输入和每次工具调用前后重新注入规则及中台状态。使用 AGENTS 导入时需开启 Trae 对应设置。现有应用仓库可通过分发包补装。

```bash
python /path/to/skills/build-system/scripts/platform_workflow.py install --project-dir /path/to/application
cd /path/to/application
python .trae/skills/system-build/scripts/platform_workflow.py resume --project-dir .
```

`resume` 从中台核验应用身份、仓库和分支，恢复构建、阶段、TODO 与 CI/CD 状态。传入 Hook 注入的 `--session-id` 可在同一仓库保存不同对话的任务关联。当前分支有多个活动构建时，通过 `--build-id` 选择当前任务。用户要求完成发布时附加 `--delivery-required`，Stop Hook 在构建执行中要求继续，最多阻断三次。用户暂停或调整任务范围时通过 `--delivery-optional` 更新完成条件。

平台记录 `skillVersion` 和 `workflowPolicyVersion`。CI 入口独立检查必需阶段、TODO、与提交绑定的命令检查结果，提交后的源码信息及流水线状态受服务端保护。发布需要可信部署回调与成功的健康检查。客户端上报的本地检查供流程核验，CI 构建结果及实际 commit 由平台直接查询 Jenkins 获取。

Trae 适配依据其官方规则、Skill 与 Hook 配置文档，实际行为还取决于客户端版本、目录信任和 Hook 设置。可运行 `python -m unittest discover -s skills/build-system/tests -v` 验证安装、会话恢复、逐次注入、发布停止条件与检查命令行为。
