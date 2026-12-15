#!/usr/bin/env python3
"""Report a generated application's build lifecycle to AI Platform."""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path


API = os.getenv("PLATFORM_API_URL", "http://124.222.172.18:8080").rstrip("/")
TOKEN = os.getenv("PLATFORM_TOKEN", "")
# These are the platform's minimum lifecycle stages, not a project TODO list.
# The LLM may report additional steps and must create project-specific TODOs.
BASELINE_STAGES = [
    {"id": "requirements", "title": "需求梳理与方案确认", "phase": "AI"},
    {"id": "repository-create", "title": "创建代码仓库", "phase": "AI"},
    {"id": "backend-build", "title": "构建后端应用", "phase": "AI"},
    {"id": "frontend-build", "title": "构建前端应用", "phase": "AI"},
    {"id": "checks", "title": "运行自检与测试", "phase": "AI"},
    {"id": "gitee-push", "title": "推送代码到 Gitee", "phase": "AI"},
    {"id": "backend-deploy", "title": "部署后端应用", "phase": "PIPELINE"},
    {"id": "gateway-publish", "title": "发布网关路由", "phase": "PIPELINE"},
]
BASELINE_BY_ID = {stage["id"]: stage for stage in BASELINE_STAGES}
MAINTENANCE_STAGE = {"id": "repository-inspect", "title": "检查已有仓库与变更影响", "phase": "AI"}
BASELINE_BY_ID[MAINTENANCE_STAGE["id"]] = MAINTENANCE_STAGE


def ensure_editable(build):
    if build.get("status") != "BUILDING" or build.get("executorSubmittedAt"):
        raise RuntimeError("该构建已结束或已提交部署；不能重写记录，请创建新的构建；日志仍可追加")


def verify_ready(build):
    progress = build.get("progress", [])
    missing = [s.get("title", s["id"]) for s in progress if s.get("phase") == "AI"
               and s.get("status") not in ("SUCCESS", "SKIPPED")]
    for required in ("checks", "gitee-push"):
        if not any(s.get("id") == required and s.get("status") == "SUCCESS" for s in progress):
            missing.append(BASELINE_BY_ID[required]["title"])
    if missing:
        raise RuntimeError("以下阶段尚未完成：" + "、".join(dict.fromkeys(missing)))
    if not build.get("todos") or any(item.get("status") != "DONE" for item in build["todos"]):
        raise RuntimeError("请创建项目 TODO 并全部完成后部署")


def now():
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


def request(method, path, body=None):
    headers = {"Accept": "application/json"}
    if body is not None:
        headers["Content-Type"] = "application/json"
    if TOKEN:
        headers["Authorization"] = f"Bearer {TOKEN}"
    data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
    req = urllib.request.Request(API + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=15) as response:
            raw = response.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode(errors="replace")
        raise RuntimeError(f"平台 API 返回 HTTP {exc.code}: {detail}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"无法连接平台 API {API}: {exc.reason}") from exc


def get_build(build_id):
    rows = request("GET", "/api/platform/builds")
    for row in rows:
        if row.get("id") == build_id:
            return row
    raise RuntimeError(f"找不到构建记录 {build_id}")


def save_build(build):
    return request("PATCH", "/api/platform/builds/" + urllib.parse.quote(build["id"], safe=""), build)


def add_log(build, message, level="INFO", step_id=None):
    event = {"time": now(), "level": level, "message": message}
    if step_id:
        event["stepId"] = step_id
    build.setdefault("logs", []).append(event)


def git_value(directory, *args):
    result = subprocess.run(["git", "-C", str(directory), *args], capture_output=True, text=True)
    return result.stdout.strip() if result.returncode == 0 else ""


def project_root(directory):
    if directory:
        root = Path(directory).resolve(strict=True)
        if not root.is_dir():
            raise RuntimeError("--project-dir 必须指向应用的项目目录")
        return root
    return Path(git_value(Path.cwd(), "rev-parse", "--show-toplevel") or Path.cwd())


def bound_app(path):
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return None
    if not isinstance(data, dict) or not isinstance(data.get("appId"), str) or not data["appId"]:
        raise RuntimeError(f"{path} 缺少有效的 appId，请核对项目绑定")
    return data["appId"]


def bind_app(path, app_id):
    path.parent.mkdir(exist_ok=True)
    # Publish the complete file without overwriting a binding created by another process.
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False, mode="w", encoding="utf-8") as f:
        temp = Path(f.name)
        json.dump({"appId": app_id}, f, ensure_ascii=False, indent=2)
        f.write("\n")
    try:
        os.link(temp, path)
    except FileExistsError:
        if bound_app(path) != app_id:
            raise RuntimeError(f"{path} 已绑定其他应用，请核对项目目录")
    finally:
        temp.unlink()


def repository_key(url):
    # Git accepts both ssh://git@host/org/repo and git@host:org/repo.
    url = re.sub(r"^git@([^/:]+):", r"ssh://git@\1/", url)
    parsed = urllib.parse.urlsplit(url.rstrip("/").removesuffix(".git"))
    return (parsed.hostname, parsed.port, parsed.path)


def start(args):
    root = project_root(args.project_dir)
    binding = root / ".aoker" / "app.json"
    bound_id = bound_app(binding)
    if bound_id and args.app_id and bound_id != args.app_id:
        raise RuntimeError(f"项目已绑定 {bound_id}，与 --app-id 不一致")
    git_root = git_value(root, "rev-parse", "--show-toplevel")
    in_repo = bool(git_root) and Path(git_root).resolve() == root.resolve()
    origin = git_value(root, "remote", "get-url", "origin") if in_repo else ""
    if origin and args.repository_url and repository_key(origin) != repository_key(args.repository_url):
        raise RuntimeError("Gitee 仓库与项目 origin 不一致，请核对项目目录和仓库")
    repo = args.repository_url or origin
    parsed_repo = urllib.parse.urlsplit(repo) if "://" in repo else None
    if parsed_repo and parsed_repo.scheme in ("http", "https") and (parsed_repo.username or parsed_repo.query):
        if args.repository_url:
            raise RuntimeError("请提供不含凭据和查询参数的仓库地址")
        repo = urllib.parse.urlunsplit((parsed_repo.scheme, parsed_repo.netloc.rsplit("@", 1)[-1], parsed_repo.path, "", ""))
    apps = request("GET", "/api/platform/apps")
    app_id = bound_id or args.app_id
    if not bound_id and repo:
        matches = [a["id"] for a in apps if a.get("repositoryUrl") and
                   repository_key(a["repositoryUrl"]) == repository_key(repo)]
        if len(matches) == 1 and not app_id:
            app_id = matches[0]
        elif matches and (app_id not in matches or (len(matches) > 1 and not args.existing)):
            raise RuntimeError("仓库已登记，请核对中台 appId，再用 --existing --app-id 恢复项目绑定")
    if not isinstance(app_id, str) or not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?", app_id):
        raise RuntimeError("无法确定应用标识；新应用需提供小写字母、数字或连字符组成的 --app-id；旧应用请核对中台登记")
    existing = next((item for item in apps if item.get("id") == app_id), None)
    if (bound_id or args.existing) and not existing:
        raise RuntimeError(f"中台找不到项目绑定的应用 {app_id}，请核对平台和 appId")
    if existing and args.app_id and not (bound_id or args.existing):
        raise RuntimeError(f"应用标识 {app_id} 已存在；请核对后使用 --existing 恢复绑定")
    registration = existing or {}
    if existing and repo and existing.get("repositoryUrl") and repository_key(repo) != repository_key(existing["repositoryUrl"]):
        raise RuntimeError("Gitee 仓库与已登记应用不一致；不能在维护流程中替换应用仓库")
    for key in ("owner", "department"):
        if existing and getattr(args, key) and registration.get(key) != getattr(args, key):
            raise RuntimeError("负责人或部门与已登记应用不一致")
    name = registration.get("name") or args.name
    owner = registration.get("owner") or args.owner
    department = registration.get("department") or args.department
    if not all((name, owner, department)):
        raise RuntimeError("请提供缺少的应用名称、负责人和部门（--name、--owner、--department）")
    branch = args.branch or (git_value(root, "branch", "--show-current") if in_repo else "") or "main"
    base_commit = args.commit or (git_value(root, "rev-parse", "--verify", "HEAD") if existing and in_repo else "")
    build_id = args.build_id or f"build-{uuid.uuid4().hex[:12]}"
    builds = request("GET", "/api/platform/builds")
    if any(item.get("id") == build_id for item in builds):
        raise RuntimeError(f"构建标识 {build_id} 已存在；每次构建必须使用新的 buildId")
    version = max([int((existing or {}).get("version", 0))] +
                  [int(b.get("version", 0)) for b in builds if b.get("appId") == app_id]) + 1
    repository_url = registration.get("repositoryUrl") or repo
    stages = [{**MAINTENANCE_STAGE} if existing and s["id"] == "repository-create" else {**s}
              for s in BASELINE_STAGES]
    app = {
        "id": app_id, "name": name, "owner": owner,
        "department": department, "description": args.description,
        "tier": args.tier, "status": "BUILDING", "version": 0,
        "repositoryUrl": repository_url, "frontendUrl": "", "backendUrl": "",
    }
    if not existing:
        request("POST", "/api/platform/apps", app)
    if not bound_id:
        bind_app(binding, app_id)
    build = {
        "id": build_id, "appId": app_id, "appName": name,
        "owner": owner, "department": department,
        "status": "BUILDING", "source": "skills/build-system/SKILL.md",
        "startedAt": now(), "updatedAt": now(), "baseCommit": base_commit, "commit": "", "branch": branch,
        "buildType": "maintenance" if existing else "initial",
        "message": "维护已登记应用" if existing else "初始构建", "version": version,
        "stages": [stage["title"] for stage in stages],
        "progress": [{**stage, "status": "TODO", "logs": []} for stage in stages],
        # TODO is intentionally empty: the LLM creates a project-specific plan.
        "todos": [],
        "repositoryUrl": repository_url, "frontendUrl": "", "backendUrl": "", "publicUrl": "",
    }
    add_log(build, f"开始为应用“{name}”创建{ '维护' if existing else '初始' }构建记录；分支 {branch or 'main'}，构建序号 {version}")
    request("POST", "/api/platform/builds", build)
    print(json.dumps({"appId": app_id, "buildId": build_id, "status": "BUILDING",
                      "buildType": build["buildType"], "bindingFile": str(binding),
                      "appStatus": registration.get("status") if existing else "BUILDING",
                      "minimumStages": stages,
                      "todos": [],
                      "nextAction": "根据需求生成项目专属 TODO，并通过 todo 命令上报；这些最低阶段可扩展但不可省略"}, ensure_ascii=False))


def update_step(args):
    build = get_build(args.build_id)
    ensure_editable(build)
    if args.status == "SKIPPED" and (args.step_id not in ("backend-build", "frontend-build") or not args.message):
        raise RuntimeError("只有本次无需修改的前/后端构建阶段可以跳过，且必须说明原因")
    progress = build.setdefault("progress", [])
    step = next((item for item in progress if item.get("id") == args.step_id), None)
    title = args.title or BASELINE_BY_ID.get(args.step_id, {}).get("title") or (step or {}).get("title", args.step_id)
    if step is None:
        step = {"id": args.step_id, "title": title, "status": "TODO", "logs": []}
        progress.append(step)
    step["title"] = title
    step["phase"] = BASELINE_BY_ID.get(args.step_id, {}).get("phase", args.phase)
    step["status"] = args.status
    step.setdefault("startedAt", now())
    if args.status in ("SUCCESS", "FAILED", "SKIPPED"):
        step["completedAt"] = now()
    event_message = args.message or f"阶段状态更新为 {args.status}"
    event = {"time": now(), "level": "ERROR" if args.status == "FAILED" else "INFO", "message": event_message, "stepId": args.step_id, "phase": step["phase"]}
    step.setdefault("logs", []).append(event)
    add_log(build, f"{title}：{event_message}", event["level"], args.step_id)
    if args.status == "FAILED":
        build["status"] = "FAILED"
        build["failedStage"] = title
        build["failure"] = args.message or "步骤执行失败"
    else:
        build["status"] = "BUILDING"
    build["updatedAt"] = now()
    save_build(build)
    print(f"已记录步骤：{title} [{args.status}]")


def add_note(args):
    if args.kind == "log":
        build = get_build(args.build_id)
        add_log(build, args.message, args.level, args.step_id)
        build["updatedAt"] = now(); save_build(build)
        print("已追加日志")
        return
    build = get_build(args.build_id)
    ensure_editable(build)
    if args.kind == "todo":
        todos = build.setdefault("todos", [])
        item = next((x for x in todos if x.get("id") == args.todo_id), None)
        if item is None:
            item = {"id": args.todo_id, "title": args.message, "createdAt": now()}
            todos.append(item)
        item["title"] = args.message
        item["status"] = args.status
        item["updatedAt"] = now()
        if args.status == "DONE":
            item["completedAt"] = now()
        add_log(build, f"TODO [{args.status}] {item['title']}", "ERROR" if args.status == "BLOCKED" else "INFO")
    else:
        add_log(build, args.message, args.level, args.step_id)
    build["updatedAt"] = now()
    save_build(build)
    print(f"已记录{ 'TODO' if args.kind == 'todo' else '日志' }：{args.message}")


def deploy(args):
    root = project_root(args.project_dir)
    build = get_build(args.build_id)
    project_id = bound_app(root / ".aoker" / "app.json")
    if project_id and project_id != build["appId"]:
        raise RuntimeError("buildId 所属应用与项目绑定的 appId 不一致")
    if args.repository_url and build.get("repositoryUrl") and repository_key(args.repository_url) != repository_key(build["repositoryUrl"]):
        raise RuntimeError("部署仓库与本次构建登记的仓库不一致")
    ensure_editable(build)
    verify_ready(build)
    branch = args.branch or build.get("branch") or "main"
    repository_url = args.repository_url or build.get("repositoryUrl")
    if not repository_url:
        raise RuntimeError("构建记录没有 Gitee 仓库地址；请通过 --repository-url 提供")
    app_id = build["appId"]
    commit = args.commit or ""
    if not re.fullmatch(r"[A-Fa-f0-9]{40}|[A-Fa-f0-9]{64}", commit):
        raise RuntimeError("部署必须通过 --commit 指定已推送的完整 Git commit SHA，不能使用基线 SHA 或浮动分支")
    build.update(repositoryUrl=repository_url, branch=branch, commit=commit, status="BUILDING", updatedAt=now())
    image_tag = args.image_tag or commit
    build["imageTag"] = image_tag
    add_log(build, f"准备触发 Jenkins CI：{branch} @ {commit}，镜像 tag={image_tag}", step_id="ci-trigger")
    save_build(build)
    result = request("POST", "/api/cicd/builds/" + urllib.parse.quote(args.build_id, safe="") + "/ci", {"gitUrl": repository_url, "gitBranch": branch, "appName": build.get("appName", app_id), "imageTag": image_tag})
    print(json.dumps({**result, "branch": branch, "commit": commit, "imageTag": image_tag}, ensure_ascii=False, indent=2))


def wait_for_build(args):
    if args.timeout_seconds <= 0 or args.interval_seconds <= 0:
        raise RuntimeError("等待超时和轮询间隔必须大于零")
    deadline = time.monotonic() + args.timeout_seconds
    build = get_build(args.build_id)
    cursor = 0
    while True:
        for event in build.get("logs", [])[cursor:]:
            print(f"{event.get('time', '')} [{event.get('level', 'INFO')}] "
                  f"{event.get('stepId', '-')} {event.get('message', '')}")
        cursor = len(build.get("logs", []))
        status = build.get("status", "")
        if status in ("PUBLISHED", "SUCCESS", "FAILED") or (status == "CD_FAILED" and build.get("retryCount", 0) >= 3):
            print(json.dumps({key: build.get(key) for key in
                              ("id", "status", "branch", "commit", "imageTag", "ci", "cd", "retryCount", "routeId", "publicUrl", "failure")},
                             ensure_ascii=False, indent=2))
            if status in ("FAILED", "CD_FAILED"):
                raise RuntimeError(build.get("failure", "部署失败"))
            if status in ("PUBLISHED", "SUCCESS") and (build.get("ci", {}).get("status") != "SUCCESS" or build.get("cd", {}).get("status") != "SUCCESS" or not any(step.get("id") == "gateway-publish" and step.get("status") == "SUCCESS" for step in build.get("progress", []))):
                raise RuntimeError("构建状态与 CI、CD 或网关阶段不一致，请查看中台日志")
            return
        if time.monotonic() >= deadline:
            raise RuntimeError(f"等待构建超时；构建仍为 {status}，请使用 buildId {args.build_id} 查看详情")
        time.sleep(args.interval_seconds)
        build = get_build(args.build_id)


def publish(args):
    build = get_build(args.build_id)
    ensure_editable(build)
    verify_ready(build)
    if args.branch != "main":
        raise RuntimeError("外部 publish 仅支持 main 生产发布；按分支部署请使用 deploy")
    if not re.fullmatch(r"[A-Fa-f0-9]{40}|[A-Fa-f0-9]{64}", args.commit):
        raise RuntimeError("发布必须指定完整 commit SHA")
    progress = {item.get("id"): item for item in build.get("progress", [])}
    if progress.get("backend-deploy", {}).get("status") != "SUCCESS":
        raise RuntimeError("外部部署必须先上报 backend-deploy 成功")
    app_id = build["appId"]
    path_prefix = "/" + app_id
    base_url = os.getenv("PLATFORM_PUBLIC_BASE_URL", "http://124.222.172.18:8081").rstrip("/")
    route_id = "app-" + app_id
    build["status"] = "PUBLISHING"
    build["updatedAt"] = now()
    gateway_step = progress.get("gateway-publish") or {
        "id": "gateway-publish", "phase": "PIPELINE", "title": "发布网关路由", "logs": []}
    gateway_step.update(status="RUNNING", startedAt=gateway_step.get("startedAt", now()))
    if not any(item.get("id") == "gateway-publish" for item in build.setdefault("progress", [])):
        build["progress"].append(gateway_step)
    add_log(build, "开始发布项目并配置网关路由")
    save_build(build)

    route = {
        "id": route_id,
        "host": os.getenv("PLATFORM_GATEWAY_HOST", "124.222.172.18"),
        "path": path_prefix + "/**",
        "uri": args.frontend_url.rstrip("/"),
        "order": 10,
        "auth": True,
        "enabled": True,
        "rate": 100,
        "retries": 0,
        "circuitBreaker": False,
        "status": "DRAFT",
        "owner": build.get("owner", "workflow-skill"),
        "stripPrefix": 1,
    }
    request("PUT", "/api/gateway/routes/" + urllib.parse.quote(route_id, safe=""), route)
    request("POST", "/api/gateway/routes/" + urllib.parse.quote(route_id, safe="") + "/publish")
    public_url = base_url + path_prefix + "/"
    gateway_step.update(status="SUCCESS", startedAt=gateway_step.get("startedAt", now()), completedAt=now())
    gateway_step.setdefault("logs", []).append({"time": now(), "level": "INFO", "message": f"{path_prefix}/** -> {args.frontend_url}，StripPrefix=1"})
    if not any(item.get("id") == "gateway-publish" for item in build.setdefault("progress", [])):
        build["progress"].append(gateway_step)
    build.update(status="PUBLISHED", repositoryUrl=args.gitee_url, frontendUrl=args.frontend_url,
                 backendUrl=args.backend_url, publicUrl=public_url, routeId=route_id,
                 routePath=path_prefix + "/**", commit=args.commit, branch=args.branch,
                 releasedAt=now(), updatedAt=now())
    add_log(build, f"网关路由 {path_prefix}/** 已发布，访问入口：{public_url}")
    save_build(build)
    request("PATCH", "/api/platform/apps/" + urllib.parse.quote(app_id, safe=""), {
        "status": "PUBLISHED", "repositoryUrl": args.gitee_url,
        "frontendUrl": args.frontend_url, "backendUrl": args.backend_url,
        "publicUrl": public_url, "routeId": route_id, "version": build.get("version", 1),
        "commit": args.commit,
    })
    print(json.dumps({"status": "PUBLISHED", "appId": app_id, "buildId": args.build_id,
                      "giteeUrl": args.gitee_url, "frontendUrl": args.frontend_url,
                      "backendUrl": args.backend_url, "publicUrl": public_url}, ensure_ascii=False, indent=2))


def fail(args):
    build = get_build(args.build_id)
    ensure_editable(build)
    build.update(status="FAILED", failure=args.message, failedStage=args.stage, updatedAt=now())
    add_log(build, f"{args.stage} 失败：{args.message}", "ERROR")
    save_build(build)
    print(f"已记录失败：{args.stage}")


def parser():
    root = argparse.ArgumentParser(description="AI 中台应用构建生命周期上报工具")
    commands = root.add_subparsers(dest="command", required=True)
    p = commands.add_parser("start", help="创建应用与初始构建中记录")
    for flag in ("name", "app-id", "owner", "department"):
        p.add_argument("--" + flag)
    p.add_argument("--project-dir", help="应用项目根目录，默认取当前 Git 仓库根目录")
    p.add_argument("--description", default="")
    p.add_argument("--tier", choices=("small", "medium"), default="small")
    p.add_argument("--existing", action="store_true", help="为已登记应用创建新版本构建记录")
    p.add_argument("--build-id")
    p.add_argument("--repository-url", default="")
    p.add_argument("--branch")
    p.add_argument("--commit", default="")
    p.set_defaults(func=start)

    p = commands.add_parser("step", help="上报构建步骤、状态和日志")
    p.add_argument("--build-id", required=True)
    p.add_argument("--step-id", required=True)
    p.add_argument("--title")
    p.add_argument("--phase", choices=("AI", "PIPELINE"), default="AI")
    p.add_argument("--status", required=True, choices=("RUNNING", "SUCCESS", "FAILED", "SKIPPED"))
    p.add_argument("--message", default="")
    p.set_defaults(func=update_step)

    p = commands.add_parser("log", help="追加构建日志")
    p.add_argument("--build-id", required=True)
    p.add_argument("--message", required=True)
    p.add_argument("--level", choices=("INFO", "WARN", "ERROR"), default="INFO")
    p.add_argument("--step-id")
    p.set_defaults(func=add_note, kind="log")

    p = commands.add_parser("deploy", help="在 AI 中台触发 Jenkins CI，随后由系统自动执行 CD")
    p.add_argument("--build-id", required=True)
    p.add_argument("--project-dir", help="应用项目根目录，用于核对 buildId")
    p.add_argument("--repository-url")
    p.add_argument("--branch")
    p.add_argument("--commit", required=True, help="本次已推送的完整 commit SHA")
    p.add_argument("--image-tag", default="")
    p.set_defaults(func=deploy)

    p = commands.add_parser("wait", help="轮询 AI 中台构建记录，直到 CI、CD 和网关发布完成")
    p.add_argument("--build-id", required=True)
    p.add_argument("--timeout-seconds", type=int, default=1800)
    p.add_argument("--interval-seconds", type=int, default=10)
    p.set_defaults(func=wait_for_build)

    p = commands.add_parser("todo", help="新增或更新构建 TODO")
    p.add_argument("--build-id", required=True)
    p.add_argument("--todo-id", required=True)
    p.add_argument("--message", required=True)
    p.add_argument("--status", choices=("OPEN", "IN_PROGRESS", "DONE", "BLOCKED"), default="OPEN")
    p.set_defaults(func=add_note, kind="todo")

    p = commands.add_parser("publish", help="完成部署、发布项目和网关路由")
    p.add_argument("--build-id", required=True)
    p.add_argument("--gitee-url", required=True)
    p.add_argument("--frontend-url", required=True)
    p.add_argument("--backend-url", required=True)
    p.add_argument("--commit", default="")
    p.add_argument("--branch", default="main")
    p.set_defaults(func=publish)

    p = commands.add_parser("fail", help="标记失败并记录原因")
    p.add_argument("--build-id", required=True)
    p.add_argument("--stage", required=True)
    p.add_argument("--message", required=True)
    p.set_defaults(func=fail)
    return root


if __name__ == "__main__":
    args = parser().parse_args()
    try:
        args.func(args)
    except (RuntimeError, KeyError, ValueError, OSError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        sys.exit(1)
