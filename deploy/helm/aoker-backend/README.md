# Aoker 后端 Kubernetes 部署

保持一个 Git 仓库和一个 Maven 父工程，三个进程分别拥有镜像、Deployment 和 Service。默认在一个命名空间内安装一个 release。

| 服务 | 镜像名 | 容器端口 | 用途 |
| --- | --- | --- | --- |
| platform-api | aoker-platform-api | 8080 | API、数据库迁移、流水线与路由控制 |
| gateway | aoker-gateway | 8081 | API 与已发布应用的流量入口 |
| deploy-server | aoker-deploy-server | 8091 | Helm 应用发布、回滚、回调 |

## 构建和推送

以下命令从仓库根目录执行。每个后端 Dockerfile 只复制对应服务已打包的 JAR 并启动 Java，不安装 Helm 或编译工具。先构建 JAR，再分别从服务目录构建镜像：

```bash
export REGISTRY_PREFIX=harbor.example.com/aoker
export IMAGE_TAG="$(git rev-parse HEAD)"
export PUSH_IMAGES=true
docker login harbor.example.com
mvn clean verify
bash ci/build-backend-images.sh
```

镜像脚本使用已打包的 JAR，构建前先检查所有所选服务的产物是否存在。只构建指定服务可执行 `bash ci/build-backend-images.sh gateway deploy-server`。默认构建全部三个。`PUSH_IMAGES=false` 时只在本地构建。

## 集群配置

准备可访问的 PostgreSQL，创建数据库和账号。数据库不随本 chart 部署。平台 API 启动时由 Flyway 运行迁移。

复制 `values.example.yaml` 为自己的集群配置，填写镜像仓库、镜像 tag、数据库、Jenkins 和对外地址。示例域名为占位符，必须替换。

在后端命名空间创建凭据。`backend-secrets.env` 使用下面的键，每个 token 单独生成；不要提交真实凭据：

```dotenv
DATABASE_PASSWORD=replace-database-password
PLATFORM_TOKEN=replace-agent-api-token
PLATFORM_CALLBACK_TOKEN=replace-deploy-callback-token
DEPLOY_SERVER_TOKEN=replace-deploy-api-token
JENKINS_TOKEN=replace-jenkins-trigger-token
```

```bash
kubectl create namespace aoker
kubectl -n aoker create secret generic aoker-backend-secrets --from-env-file=backend-secrets.env
kubectl -n aoker create secret docker-registry aoker-registry \
  --docker-server=harbor.example.com \
  --docker-username="$REGISTRY_USER" --docker-password="$REGISTRY_PASSWORD"
```

chart 将 API 的 deploy-server、回调地址和 gateway 的控制面地址配置成集群 Service 地址。前端若放在同一命名空间，现有 nginx 的 `platform-api:8080` 可以直接使用。网关 Ingress 默认关闭，可在集群配置中启用并设置域名、IngressClass 和 TLS；应用链接的域名也需解析到对应入口。前端镜像及其入口由前端部署单独管理。

## deploy-server 的权限与应用 chart

deploy-server 使用独立 ServiceAccount 和目标命名空间内的 Role/RoleBinding。`deployServer.targetNamespaces` 列出允许发布应用的命名空间，默认 `aoker-apps`；应用登记时填写相同的 namespace。已有命名空间请配置 `create: false`。chart 创建的目标命名空间带保留标记，卸载后端时不会自动删除业务命名空间。

deploy-server 的发布功能需要 Helm CLI。Kubernetes chart 通过 `deployServer.helmImage` 指定的 init 容器将其复制到共享临时卷；Compose 通过 `HELM_BINARY_PATH` 挂载同架构的 Linux Helm 3 可执行文件。应用镜像仅包含 Java 和 JAR。应用发布需要的 Deployment、Service、Ingress、Job、ConfigMap、Secret、PVC 等权限仅限这些命名空间；不授予集群管理员权限。应用 chart 若还包含 CRD、Namespace 或 RBAC 对象，需要运维另行预置相关资源。chart 设置 `DEPLOY_CREATE_NAMESPACE=false`，避免发布时需要创建集群级命名空间的权限；本地运行仍默认支持自动创建命名空间。

应用的 Helm chart 必须在 deploy-server 容器内可读。可使用 `oci://registry.example.com/charts/app`，或把本地 chart 放到共享 PVC，并设置 `deployServer.chartsClaim` 挂载到 `/charts`，应用登记使用该路径。Jenkins 工作区中的 `./deploy/helm` 不会自动出现在另一个 Pod 内。OCI 私有仓库的 Helm 凭据、业务镜像拉取凭据也需要在对应容器和目标命名空间配置。

## 安装和更新

```bash
helm lint deploy/helm/aoker-backend -f /path/to/cluster-values.yaml
helm template aoker deploy/helm/aoker-backend -n aoker -f /path/to/cluster-values.yaml
helm upgrade --install aoker deploy/helm/aoker-backend \
  --namespace aoker --create-namespace \
  --values /path/to/cluster-values.yaml \
  --atomic --wait --timeout 10m
kubectl -n aoker get deployment,pod,service
```

每个服务使用独立的 Deployment，可单独设置镜像 tag：

```bash
helm upgrade aoker deploy/helm/aoker-backend -n aoker \
  -f /path/to/cluster-values.yaml \
  --set-string services.gateway.image.tag=replace-gateway-commit \
  --atomic --wait --timeout 10m
```

更新 Secret 后需要重启读取它的服务：`kubectl -n aoker rollout restart deployment/aoker-platform-api deployment/aoker-deploy-server`。

## Jenkins

为本仓库新建 Pipeline from SCM，Script Path 填 `Jenkinsfile.backend`。该文件负责中台自身的三个后端服务；应用仓库继续走 `common-ci`。

Jenkins 执行节点需要 Bash、Git、启用 BuildKit 的 Docker 引擎；启用发布时还需要 Helm 3 和集群网络。Maven 校验运行在 JDK 21 镜像中，工作区必须位于 Docker 引擎可挂载的路径。这里使用宿主执行节点的 Docker；若节点自身也是容器，需要把 Jenkins 工作区以相同绝对路径提供给 Docker 引擎。

配置以下参数和 Jenkins 凭据：

- `REGISTRY_PREFIX`：例如 `harbor.example.com/aoker`，不带 `https://`。
- `REGISTRY_CREDENTIALS_ID`：镜像仓库 username/password 凭据 ID。
- `IMAGE_TAG`：默认使用检出的完整 Git commit。
- `DEPLOY_TO_K8S`：默认关闭；集群配置与 Secrets 准备好后开启。
- `KUBECONFIG_CREDENTIALS_ID`：secret-file 类型 kubeconfig 凭据 ID。
- `K8S_NAMESPACE` / `RELEASE_NAME`：默认都是 `aoker`。
- `VALUES_FILE`：仓库内的集群配置路径；不要直接使用未修改的示例文件。

流水线先执行所有模块的 `clean verify`，再分别构建和推送三个镜像，最后可选执行 `helm upgrade --install` 并等待就绪。任一步骤失败会保留原始命令输出和退出码，Maven 测试报告作为 Jenkins 构件归档。Dockerfile 只包含 Java 运行时和服务 JAR；Kubernetes chart 使用 `deployServer.helmImage` 指定独立 Helm 工具容器，并将 Helm CLI 放入 deploy-server Pod 的共享临时卷。

## 从旧版本升级

项目目录已调整为根目录的 `platform-api/`、`gateway/`、`deploy-server/`，前端目录为 `ai-center-web/`。在仓库根目录执行 `mvn clean verify`，Docker 构建上下文为各服务自己的目录。

旧 Docker executor 服务、`/api/executor/jobs` 接口及 Docker-in-Docker 配置已移除。升级前结束旧 executor 的执行任务；旧 Docker 部署的业务容器不会自动迁移到 Kubernetes，需要重新走 Jenkins → deploy-server → Helm 发布。移除自定义 values 中旧服务的配置，并使用本版本 values 升级，避免沿用 `--reuse-values`。Helm 会删除同一 release 中被移除的旧 Deployment 和 Service，其他方式安装的旧服务需自行下线。

Flyway V9 将历史构建的 `executorSubmittedAt` 改名为 `pipelineSubmittedAt`，保留提交时间及现有构建、日志和路由，删除废弃的部署锁表。旧 Flyway 迁移保持不变。应用仓库应重新运行本仓库的 `platform_workflow.py install --project-dir <应用目录>` 更新分发脚本。
