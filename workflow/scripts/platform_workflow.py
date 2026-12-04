#!/usr/bin/env python3
"""Report a generated application's build lifecycle to AI Platform."""

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone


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
    {"id": "frontend-deploy", "title": "部署前端应用", "phase": "PIPELINE"},
    {"id": "gateway-publish", "title": "发布网关路由", "phase": "PIPELINE"},
]
BASELINE_BY_ID = {stage["id"]: stage for stage in BASELINE_STAGES}
PRE_PUBLISH_STAGES = [stage for stage in BASELINE_STAGES if stage["id"] != "gateway-publish"]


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


def add_log(build, message, level="INFO"):
    build.setdefault("logs", []).append({"time": now(), "level": level, "message": message})


def start(args):
    app_id = args.app_id
    if not app_id or not all(c.islower() or c.isdigit() or c == "-" for c in app_id) or app_id[0] == "-" or app_id[-1] == "-":
        raise RuntimeError("app-id 只能使用小写字母、数字和连字符，且不能以连字符开头或结尾")
    apps = request("GET", "/api/platform/apps")
    existing = next((item for item in apps if item.get("id") == app_id), None)
    if existing and not args.existing:
        raise RuntimeError(f"应用标识 {app_id} 已存在；请使用修改已发布应用的流程，不能覆盖现有应用")
    if args.existing and not existing:
        raise RuntimeError(f"找不到待修改的应用 {app_id}")
    if existing and (existing.get("owner") != args.owner or existing.get("department") != args.department):
        raise RuntimeError("负责人或部门与已登记应用不一致；变更负责人/部门需先走平台变更流程")
    build_id = args.build_id or f"build-{uuid.uuid4().hex[:12]}"
    app = {
        "id": app_id, "name": args.name, "owner": args.owner,
        "department": args.department, "description": args.description,
        "tier": args.tier, "status": "BUILDING", "version": 1,
        "repositoryUrl": "", "frontendUrl": "", "backendUrl": "",
    }
    if existing:
        app["status"] = "BUILDING"
        app["version"] = int(existing.get("version", 0)) + 1
        request("PATCH", "/api/platform/apps/" + urllib.parse.quote(app_id, safe=""), {"status": "BUILDING"})
    else:
        request("POST", "/api/platform/apps", app)
    build = {
        "id": build_id, "appId": app_id, "appName": args.name,
        "owner": args.owner, "department": args.department,
        "status": "BUILDING", "source": "workflow/SKILL.md",
        "startedAt": now(), "updatedAt": now(), "commit": "", "message": "修改已发布应用" if existing else "初始构建",
        "stages": [stage["title"] for stage in BASELINE_STAGES],
        "progress": [{**stage, "status": "TODO", "logs": []} for stage in BASELINE_STAGES],
        # TODO is intentionally empty: the LLM creates a project-specific plan.
        "todos": [],
        "repositoryUrl": "", "frontendUrl": "", "backendUrl": "", "publicUrl": "",
    }
    add_log(build, f"开始为应用“{args.name}”创建初始构建记录")
    request("POST", "/api/platform/builds", build)
    print(json.dumps({"appId": app_id, "buildId": build_id, "status": "BUILDING",
                      "minimumStages": BASELINE_STAGES,
                      "todos": [],
                      "nextAction": "根据需求生成项目专属 TODO，并通过 todo 命令上报；这些最低阶段可扩展但不可省略"}, ensure_ascii=False))


def update_step(args):
    build = get_build(args.build_id)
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
    add_log(build, f"{title}：{event_message}", event["level"])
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
    build = get_build(args.build_id)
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
        add_log(build, args.message, args.level)
    build["updatedAt"] = now()
    save_build(build)
    print(f"已记录{ 'TODO' if args.kind == 'todo' else '日志' }：{args.message}")


def publish(args):
    build = get_build(args.build_id)
    progress = {item.get("id"): item for item in build.get("progress", [])}
    missing = [stage["title"] for stage in PRE_PUBLISH_STAGES
               if progress.get(stage["id"], {}).get("status") != "SUCCESS"]
    if missing:
        raise RuntimeError("以下步骤尚未成功，不能发布：" + "、".join(missing))
    pending_todos = [item.get("title", item.get("id", "未命名任务"))
                     for item in build.get("todos", []) if item.get("status") != "DONE"]
    if pending_todos:
        raise RuntimeError("LLM 规划的 TODO 尚未全部完成，请先逐项更新为 DONE：" + "、".join(pending_todos))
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
        "publicUrl": public_url, "routeId": route_id, "version": 1,
        "commit": args.commit,
    })
    print(json.dumps({"status": "PUBLISHED", "appId": app_id, "buildId": args.build_id,
                      "giteeUrl": args.gitee_url, "frontendUrl": args.frontend_url,
                      "backendUrl": args.backend_url, "publicUrl": public_url}, ensure_ascii=False, indent=2))


def fail(args):
    build = get_build(args.build_id)
    build.update(status="FAILED", failure=args.message, failedStage=args.stage, updatedAt=now())
    add_log(build, f"{args.stage} 失败：{args.message}", "ERROR")
    save_build(build)
    request("PATCH", "/api/platform/apps/" + urllib.parse.quote(build["appId"], safe=""), {"status": "FAILED"})
    print(f"已记录失败：{args.stage}")


def parser():
    root = argparse.ArgumentParser(description="AI 中台应用构建生命周期上报工具")
    commands = root.add_subparsers(dest="command", required=True)
    p = commands.add_parser("start", help="创建应用与初始构建中记录")
    for flag in ("name", "app-id", "owner", "department"):
        p.add_argument("--" + flag, required=True)
    p.add_argument("--description", default="")
    p.add_argument("--tier", choices=("small", "medium"), default="small")
    p.add_argument("--existing", action="store_true", help="为已登记应用创建新版本构建记录")
    p.add_argument("--build-id")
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
    p.set_defaults(func=add_note, kind="log")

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
    except (RuntimeError, KeyError, ValueError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        sys.exit(1)
