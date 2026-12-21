# AI 中台

AI 中台负责记录应用构建生命周期，并在代码推送后自动触发 Jenkins CI、独立 Jenkins CD Pipeline 和网关发布。用户电脑上的 Agent 负责生成代码、自检、推送 Gitee 和上报 CI 前的日志。推送完成后，Agent 每 5 秒查询中台对应构建记录，等待完成状态。

## 项目结构

```text
ai-center-web/                         React + TypeScript + Vite 控制台
platform-api/                          平台 API、CI/CD 编排、构建日志和网关控制面
gateway/                               Spring Cloud Gateway 数据面
pom.xml                                两个后端服务共用的 Maven 父工程
deploy/helm/aoker-backend/              平台 API 和网关的 Kubernetes Helm chart
Jenkinsfile.backend                    后端校验、镜像构建推送及可选部署
skills/build-system/                   分发给用户的新建与维护 Skill
```

应用统一由 Jenkins 的 `common-ci` 构建镜像，再由独立的 `common-cd` 部署到 Kubernetes；platform-api 负责参数、状态轮询、失败重试与网关编排。原 deploy-server 模块及部署回调接口已移除。升级已有环境见 [升级说明](deploy/helm/aoker-backend/README.md#从旧版本升级)。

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

在 Jenkins 中为本仓库使用 `Jenkinsfile.backend`，填写镜像仓库及凭据；该流水线先校验全部模块，再构建推送两个镜像，可通过 `DEPLOY_TO_K8S` 开启 Helm 发布。它与应用使用的 `common-ci`、`common-cd` 分开。

Kubernetes 使用 `deploy/helm/aoker-backend` chart。先配置数据库、Secrets、镜像仓库及 Jenkins CI/CD 地址，再安装。详细配置、限制和命令见 [后端部署说明](deploy/helm/aoker-backend/README.md)。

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
