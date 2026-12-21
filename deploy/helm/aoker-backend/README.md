# 平台 API 和网关部署到 Kubernetes

此 Chart 只部署两个中台服务。应用发布由外部 Jenkins CD Pipeline 执行。

| 模块 | 镜像 | 端口 |
| --- | --- | --- |
| platform-api | aoker-platform-api | 8080 |
| gateway | aoker-gateway | 8081 |

## 构建镜像

在仓库根目录运行：

```bash
mvn clean verify
export REGISTRY_PREFIX=harbor.example.com/aoker
export IMAGE_TAG="$(git rev-parse HEAD)"
export PUSH_IMAGES=true
bash ci/build-backend-images.sh
```

可指定模块，例如 `bash ci/build-backend-images.sh gateway`。`PUSH_IMAGES=false` 时只构建本地镜像。Dockerfile 复制已打包 JAR，不在镜像内运行 Maven。

## 配置

数据库不随 Chart 部署。先准备 PostgreSQL 数据库与账号，再复制 `values.example.yaml` 并填写集群配置。

- `jenkins.url`：CI 任务的 `/buildWithParameters` 地址。
- `jenkins.cdUrl`：CD 任务的 `/buildWithParameters` 地址，默认 `http://124.222.172.18:8080/job/common-cd/buildWithParameters`。
- `jenkins.username`：API Token 所属用户。CI 触发、CD 触发及状态查询共用 Basic 认证。
- `cd.harborHost` / `cd.harborProject`：应用镜像仓库，默认 `124.222.172.18:80/library`，应与 CI 推送地址一致。
- `cd.namespace` / `cd.replicas`：缺省为 `default` / `1`。
- `cd.frontendPort` / `cd.backendPort`：默认容器端口 `80` / `8080`。
- `cd.servicePort`：`0` 表示 Service 端口与容器端口相同；若 CD Pipeline 固定创建 80 端口的 Service，设为 `80`。仅影响网关上游地址。

单个应用可配置 `namespace`、`replicas`、`containerPort`、`servicePort`、`harborHost`、`harborProject`，覆盖全局默认值。新构建继承配置，CD 重试复用已保存参数。

创建 Secret，真实凭据不提交仓库。`backend-secrets.env` 包含：

```dotenv
DATABASE_PASSWORD=replace-database-password
PLATFORM_TOKEN=replace-agent-api-token
JENKINS_API_TOKEN=replace-jenkins-user-api-token
```

```bash
kubectl create namespace aoker
kubectl -n aoker create secret generic aoker-backend-secrets --from-env-file=backend-secrets.env
kubectl -n aoker create secret docker-registry aoker-registry \
  --docker-server=harbor.example.com \
  --docker-username="$REGISTRY_USER" --docker-password="$REGISTRY_PASSWORD"
```

平台 Pod 不挂载 Kubernetes ServiceAccount token，不安装 Helm，不持有应用集群 kubeconfig。目标集群凭据、镜像拉取认证、资源部署和 rollout 检查由 Jenkins CD Pipeline 管理。Pipeline 必须在部署就绪后才返回 SUCCESS；中台读取 Jenkins queue/build 状态并核验七个参数，然后发布网关。

CD 参数为 `APP_NAME`、`IMAGE_TAG`、`HARBOR_HOST`、`HARBOR_PROJECT`、`NAMESPACE`、`REPLICAS`、`CONTAINER_PORT`。Pipeline 需按 `APP_NAME` 创建同名 Service，中台网关须能访问目标命名空间的 Service DNS。

## 安装与更新

```bash
helm lint deploy/helm/aoker-backend -f /path/to/cluster-values.yaml
helm template aoker deploy/helm/aoker-backend -n aoker -f /path/to/cluster-values.yaml
helm upgrade --install aoker deploy/helm/aoker-backend \
  --namespace aoker --create-namespace \
  --values /path/to/cluster-values.yaml \
  --atomic --wait --timeout 10m
```

更新 Secret 后执行 `kubectl -n aoker rollout restart deployment/aoker-platform-api`。

前端位于同一命名空间时，nginx 上游可使用 `platform-api:8080`。可通过 `ingress` 配置开启网关入口，应用域名需正确解析。

## Jenkinsfile.backend

本仓库使用 `Jenkinsfile.backend` 完成两个中台模块的校验、镜像推送与可选 Helm 发布。它与应用仓库使用的 `common-ci`、`common-cd` 分开。填写 `REGISTRY_PREFIX`、镜像仓库凭据，若启用 `DEPLOY_TO_K8S`，还需配置 `KUBECONFIG_CREDENTIALS_ID`、`K8S_NAMESPACE`、`RELEASE_NAME` 和 `VALUES_FILE`。任务归档 Maven 测试报告并保留命令失败信息。

## 从旧版本升级

deploy-server 模块、镜像、Deployment、Service、RBAC、Helm 工具安装与应用部署回调接口已移除。先等待旧部署结束，再迁移到 Jenkins CD Pipeline。移除自定义 values 中 `services.deploy-server`、`deployServer` 配置，增加 `jenkins.cdUrl`、`cd` 配置，并更新 Jenkins API Token Secret。使用本版本 values 升级，避免 `--reuse-values`。

Helm 升级会删除同一 release 中已移除的旧部署服务资源。以前独立安装的部署服务需自行下线；被保留的应用命名空间与业务工作负载不应删除。

已有构建历史和已发布路由保持不变。旧版 `CD_RUNNING` 如果没有 Jenkins queue/build 信息，中台会标记 CD 失败并提示在控制台重试，不会把旧回调当成 Jenkins 成功。重试保留通过 CI 的镜像，生成新的 CD 尝试。旧 `/api/cicd/builds/{id}/events`、`/status` 接口不再接受部署结果。
