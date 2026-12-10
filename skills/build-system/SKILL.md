---
name: system-build
description: 创建内部应用，并持续维护、测试、发布和回滚已有应用；按 Git 分支生成独立部署记录和网关预览入口。
---

# 内部应用构建与维护

将本文件与 `scripts/platform_workflow.py` 一起交给使用者的 LLM。Skill 覆盖新应用和已有应用的完整生命周期。每次代码变更都创建独立构建记录，保留仓库、分支、commit、TODO、阶段、部署日志和交付地址。

## 工作原则

1. 每个新项目或维护需求都有唯一 `buildId`。维护时创建新构建记录，不覆盖历史构建；同一个 `buildId` 串联 LLM 开发、测试和 Executor 部署日志。
2. 创建构建记录后再改代码。部署必须固定到实际推送到 Gitee 的 commit SHA，不能只记录浮动分支头。
3. `main` 默认是生产通道。其他分支默认生成独立预览路由；只有用户明确要求时，才把非 `main` 分支部署到 `production`。
4. 新容器健康检查通过后，平台再更新对应网关路由。旧容器会保留，直到新版本经过网关验证，便于快速恢复；Executor MVP 不自动清理旧容器。
5. 按阶段记录有用的操作、测试、版本、健康检查和失败细节。日志不能包含令牌、密码、私钥、用户数据或其他秘密。
6. 构建或部署失败时保留原始错误和失败记录；不把未验证的分支、commit 或地址报告为成功。

## 安全边界与应用约定

适用于内部小应用、报表、查询页、表单和轻量审批。处理核心数据、面向公网、需要长期后台任务或超出资源限制时，暂停自动部署并请用户确认合适的平台方案。

Executor 会执行仓库中的 Dockerfile。只部署用户授权的 Gitee 仓库；私有仓库凭据应由平台安全配置，不能放入 URL、Skill 命令、环境变量日志或请求体。Executor 目前以单个 Docker 容器为一个部署单元，默认容器端口为 `8080`，健康检查默认访问 `GET /healthz`。不支持多容器 Compose 项目、自动滚动副本扩缩或自动清理旧容器。

新应用默认使用 React + TypeScript + Vite 前端、JDK 21 + Spring Boot 后端和 PostgreSQL。项目已有技术栈优先沿用。应用标识创建后保持稳定；负责人和部门使用用户提供或平台身份上下文中的真实值，不得猜测。

## 中台连接与工具

从安全凭据存储读取配置，不把真实令牌写入仓库或最终回复：

```bash
export PLATFORM_API_URL="https://ai-platform.example.internal"
export PLATFORM_TOKEN="从安全凭据存储读取"
export PLATFORM_PUBLIC_BASE_URL="https://ai-platform.example.internal"
export PLATFORM_GATEWAY_HOST="apps.example.internal"
```

工具位于 `scripts/platform_workflow.py`，需要 Python 3.9+，仅使用标准库：

- `start`：登记应用，并创建新的构建记录；已有应用使用 `--existing` 创建维护版本。
- `step`、`log`、`todo`：记录阶段状态、带阶段标识的日志和项目 TODO。
- `deploy`：把当前构建记录提交给 Executor，指定分支和部署通道。
- `wait`：轮询同一个构建记录，逐条打印 Executor 回传的日志，直到成功或失败。
- `publish`：仅用于没有使用 Executor 自动发布网关的外部部署流程。Executor 成功时平台会自动发布路由，不要再调用 `publish` 覆盖该路由。

## 每次需求都先创建构建记录

先确认这是新应用还是已有应用的维护。一次只问确实缺失的信息，例如应用标识/负责人、目标分支、预期部署通道。取得仓库 URL、工作分支和当前基线 commit 后，先创建构建记录。

新建应用：

```bash
python scripts/platform_workflow.py start \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --description "按区域查看每周销售汇总" --tier small \
  --repository-url "https://gitee.com/company/sales-weekly-report.git" \
  --branch main
```

维护已有应用时，使用相同 `appId`、负责人、部门和仓库，带 `--existing`。脚本会校验现有应用并分配新的构建序号；只有生产发布成功才更新应用的线上版本；不要用新 `appId` 伪装维护，也不要复用旧 `buildId`：

```bash
python scripts/platform_workflow.py start --existing \
  --name "销售周报查询" --app-id sales-weekly-report \
  --owner hong.gildong --department 销售运营 \
  --repository-url "https://gitee.com/company/sales-weekly-report.git" \
  --branch feature/export-csv --commit "<开始修改前的基线 SHA>"
```

保存返回的 `buildId`，后续所有阶段、日志、TODO 和部署必须使用它。已有项目先检查 `git status`、远程地址、当前分支、最近提交和未提交改动；先向用户说明会保留或处理的本地改动，再开始修改。不要覆盖用户未提交的代码。

## 记录计划、实现和验证

阅读相关代码、配置和测试，明确本次修改的影响范围。为实际工作建立稳定 ID 的 TODO，例如影响分析、实现、回归测试、迁移/兼容验证和回滚准备。TODO 用于部署前开发与验证；发布后的真实入口验收通过 `log` 追加记录。任务状态独立于阶段状态：开始时 `IN_PROGRESS`，完成后 `DONE`，受阻时 `BLOCKED` 并记录原因。

新建应用使用 `repository-create` 阶段，维护使用 `repository-inspect` 检查已有代码及影响范围；其余阶段按 `start` 返回的列表上报。单容器项目不要求独立的前端部署阶段。没有对应组件或本次无需改动的 `backend-build` / `frontend-build` 可用 `SKIPPED` 并说明原因，`checks` 和 `gitee-push` 必须成功。阶段开始/结束都用 `step` 上报；每个关键决策、测试命令及结果、代码提交和部署结果用 `log` 上报。传入 `--step-id`，让日志可以在构建详情中按阶段筛选。示例：

```bash
python scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id requirements --status RUNNING --message "分析导出功能和现有分页接口影响"
python scripts/platform_workflow.py log --build-id "$BUILD_ID" --step-id requirements --message "确认变更仅影响报表导出，不改变现有查询权限"
python scripts/platform_workflow.py step --build-id "$BUILD_ID" --step-id requirements --status SUCCESS --message "影响范围与验收条件已确认"
python scripts/platform_workflow.py todo --build-id "$BUILD_ID" --todo-id export-regression --status OPEN --message "覆盖大数据量和无权限场景的导出回归测试"
```

运行与项目匹配的生产构建、测试、静态检查和健康检查。把命令摘要、通过/失败数量、失败摘要及修复结果写入日志；详细逐行 Docker/Git 输出由 Executor 自动回传。不要只写“测试通过”，也不要把日志中的敏感值复制到平台。

修改完成后检查 `git diff`，确认只包含本次需求；提交到用户指定分支并推送 Gitee。记录最终 commit SHA 和分支。没有成功推送的 commit 不得部署。

## 部署与分支通道

在测试和 Gitee 推送成功后，用 `deploy` 部署同一个 `buildId`。脚本先校验 AI 阶段和 TODO 全部完成、最终 commit 是完整 SHA，再把当前构建关联到 Executor 任务。开始时传入的 `--commit` 只记为 `baseCommit`，不能代替部署时的最终 SHA。

```bash
python scripts/platform_workflow.py deploy --build-id "$BUILD_ID" \
  --repository-url "$GITEE_URL" --branch "$BRANCH" --commit "$COMMIT_SHA"
python scripts/platform_workflow.py wait --build-id "$BUILD_ID" --timeout-seconds 1800
```

通道规则：

- `main` 默认使用 `production`，路由 ID 为 `app-<appId>`，路径为 `/<appId>`。
- 其他分支默认以分支名作为独立通道（分支名恰为 `production` 时使用 `branch-production`），例如 `feature/export-csv` 会生成独立路由和 `/preview/<appId>/feature-export-csv-<hash>` 预览路径；短 hash 用于避免不同分支清理后重名。同一分支后续部署会更新自己的预览路由，不影响生产路由，也不会覆盖应用的生产版本信息。
- 若要把非 `main` 分支发布到生产，必须得到用户明确要求，再显式传 `--deployment-name production`。不要把功能分支默认切到正式入口。
- `PLATFORM_GATEWAY_HOST` 必须指向可访问的网关 Host。需要自定义域名、路径或路由 ID 时，通过 `--gateway-host`、`--gateway-path`、`--route-id` 指定，并确认它们符合团队路由规则。

Executor 会依次克隆指定分支、检出 SHA、构建镜像、启动新容器、检查健康端点；只有健康检查通过后，平台才更新对应路由。命令输出、退出码、耗时、健康检查等待结果和最后 200 行容器启动日志，都会带时间、日志级别和阶段 ID 写入同一 `buildId`。回调先保存在 Executor 数据卷的 `outbox/`，失败后每 5 秒重试；事件 ID 去重，状态回调幂等，避免网络重试重复发布。同一通道有运行中的部署时，新提交返回冲突；其他通道可独立部署。等待完成后核对构建记录中的 `branch`、`commit`、`deploymentName`、`routeId`、状态和 `publicUrl`。

## 已有应用的安全替换与回滚

当前单容器 Docker 实现采用蓝绿式替换：新容器就绪后切网关，旧容器保留。它不包含多副本分批滚动、连接排空或自动回收；不要承诺所有请求绝对无中断。数据库变更应同时兼容切换期间的新旧版本。切换顺序：

1. 每次改动新建维护构建记录，记录基线 SHA、目标分支、变更和验收 TODO。
2. 在 Gitee 固定到新 SHA，测试通过后部署到该分支对应的通道。
3. Executor 在旧容器仍运行时启动新容器并执行健康检查。检查失败时新容器会被移除，旧路由和旧服务继续提供流量。
4. 检查成功后平台在事务中直接更新已发布路由、应用版本和构建状态，保留原路由快照及已有路由策略，不经过临时草稿状态；网关按配置的刷新周期（默认 10 秒）同步。等待刷新后，通过真实 Host 和路径检查网关响应、关键页面/API 和应用日志。
5. 静态资源和客户端路由需匹配实际入口路径（例如 Vite `base`）；使用独立域名根路径时通过参数指定。生产通道验证通过后记录完成；预览通道验证不会替代生产发布。旧容器目前保留作为回退保障，Executor 尚无自动回收功能，不得声称旧容器已删除。

若新版本验证失败，不要反复覆盖生产路由。保留失败构建和日志，按团队回滚策略重新部署上一个已知良好的 commit 到同一部署通道；这样会生成新的回滚构建记录，并在健康后切回该版本。记录触发原因、回滚 commit、验证结果和后续修复 TODO。网关切换后仍不可用时，立即停止自动重试并联系平台管理员。

## 失败、重试和最终交付

开发阶段代码或配置问题可修复后重新测试，最多自动重试 3 次；中间错误用 `log --level ERROR` 追加，不删除原错误。只有最终失败才用 `step --status FAILED` 或 `fail` 结束构建。已提交 Executor 或已结束的构建不可重用；修复后部署或回滚必须新建构建记录。仓库权限、令牌、配额、Docker、Executor、数据库或网关问题停止重试，记录失败阶段和可操作原因。Executor 接手后的阶段和最终状态由回调更新，人工补充信息用 `log`；不要创建假地址或把失败构建置为发布成功。

最终回复按本次工作提供：构建 ID、应用版本、Gitee 仓库与 commit、部署分支/通道、生产或预览网关地址、构建和测试结果。维护需求还要简述变更内容；失败或回滚时说明当前线上版本状态及未完成事项。只列出实际验证过的地址和结果。

Executor 的回调队列持久化，但执行任务本身目前仍在线程池中，不支持进程重启后自动续跑。若进程在部署中退出，先由管理员核实容器和任务确已停止，再处理遗留构建及部署通道锁；不要直接释放锁并启动竞争任务。网关发布事务失败时，回调保留并重试，原路由不会以半完成状态提交。
