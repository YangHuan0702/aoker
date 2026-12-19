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

from project_guard import (POLICY_VERSION, SKILL_VERSION, install_project, read_json,
                           state_path, write_state, published)


API = os.getenv("PLATFORM_API_URL", "http://124.222.172.18:8082").rstrip("/")
TOKEN = os.getenv("PLATFORM_TOKEN", "")
REQUEST_TIMEOUT = 15
# These are the platform's minimum lifecycle stages, not a project TODO list.
# The LLM may report additional steps and must create project-specific TODOs.
BASELINE_STAGES = [
    {"id": "requirements", "title": "需求梳理与方案设计", "phase": "AI"},
    {"id": "repository-create", "title": "创建代码仓库", "phase": "AI"},
    {"id": "backend-build", "title": "构建后端应用", "phase": "AI"},
    {"id": "frontend-build", "title": "构建前端应用", "phase": "AI"},
    {"id": "checks", "title": "运行自检与测试", "phase": "AI"},
    {"id": "gitee-push", "title": "推送代码到 Gitee", "phase": "AI"},
    {"id": "ci-build", "title": "Jenkins CI 构建", "phase": "PIPELINE"},
    {"id": "backend-deploy", "title": "部署后端应用", "phase": "PIPELINE"},
    {"id": "gateway-publish", "title": "发布网关路由", "phase": "PIPELINE"},
]
BASELINE_BY_ID = {stage["id"]: stage for stage in BASELINE_STAGES}
MAINTENANCE_STAGE = {"id": "repository-inspect", "title": "检查已有仓库与变更影响", "phase": "AI"}
BASELINE_BY_ID[MAINTENANCE_STAGE["id"]] = MAINTENANCE_STAGE
FRONTEND_DEPLOY_STAGE = {"id": "frontend-deploy", "title": "部署前端应用", "phase": "PIPELINE"}
BASELINE_BY_ID[FRONTEND_DEPLOY_STAGE["id"]] = FRONTEND_DEPLOY_STAGE


def ensure_editable(build):
    if build.get("status") != "BUILDING" or build.get("pipelineSubmittedAt"):
        raise RuntimeError("该构建已结束或已提交部署；不能重写记录，请创建新的构建；日志仍可追加")


def verify_ready(build, push_report=False):
    progress = build.get("progress", [])
    missing = [s.get("title", s["id"]) for s in progress if s.get("phase") == "AI"
               and s.get("status") not in ("SUCCESS", "SKIPPED")
               and not (push_report and s.get("id") == "gitee-push")]
    for required in (("checks",) if push_report else ("checks", "gitee-push")):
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
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as response:
            raw = response.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as exc:
        detail = exc.read().decode(errors="replace")
        raise RuntimeError(f"平台 API 返回 HTTP {exc.code}: {detail}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"无法连接平台 API {API}: {exc.reason}") from exc


def get_build(build_id):
    return request("GET", "/api/platform/builds/" + urllib.parse.quote(build_id, safe=""))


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
        root = Path(directory).expanduser().resolve()
        root.mkdir(parents=True, exist_ok=True)
        if not root.is_dir():
            raise RuntimeError("--project-dir 必须指向应用的项目目录")
        return root
    return Path(git_value(Path.cwd(), "rev-parse", "--show-toplevel") or Path.cwd())


def project_binding(path):
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    if not isinstance(data, dict) or not isinstance(data.get("appId"), str) or not data["appId"]:
        raise RuntimeError(f"{path} 缺少有效的 appId，请核对项目绑定")
    if data.get("component") or data.get("systemId"):
        validate_component(data.get("systemId"), data.get("component"), data["appId"])
    return data


def validate_component(system_id, component, app_id):
    if (not isinstance(system_id, str)
            or not re.fullmatch(r"[a-z0-9](?:[a-z0-9-]*[a-z0-9])?", system_id)
            or component not in ("frontend", "backend")):
        raise RuntimeError("分离仓库需同时指定有效的 --system-id 和 --component frontend|backend")
    if app_id != f"{system_id}-{component}":
        raise RuntimeError("分离仓库的 appId 必须为 <systemId>-<component>")
    if len(app_id) > 53:
        raise RuntimeError("分离仓库的 appId 长度不能超过 应用标识的 53 字符限制")


def bind_app(path, app_id, system_id=None, component=None):
    path.parent.mkdir(exist_ok=True)
    # Publish the complete file without overwriting a binding created by another process.
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False, mode="w", encoding="utf-8") as f:
        temp = Path(f.name)
        data = {"appId": app_id}
        if component:
            data.update(systemId=system_id, component=component)
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.write("\n")
    try:
        os.link(temp, path)
    except FileExistsError:
        if project_binding(path) != data:
            raise RuntimeError(f"{path} 已绑定其他应用，请核对项目目录")
    finally:
        temp.unlink()


def repository_key(url):
    # Git accepts both ssh://git@host/org/repo and git@host:org/repo.
    url = re.sub(r"^git@([^/:]+):", r"ssh://git@\1/", url)
    parsed = urllib.parse.urlsplit(url.rstrip("/").removesuffix(".git"))
    return (parsed.hostname, parsed.port, parsed.path)


def gitee_token():
    """Read the per-user secret; the distributable skill never contains it."""
    token = os.getenv("GITEE_TOKEN", "").strip()
    if token:
        return token
    config_root = Path(os.getenv("XDG_CONFIG_HOME", str(Path.home() / ".config")))
    path = config_root / "aoker" / "credentials.json"
    try:
        if path.exists():
            if os.name != "nt" and path.stat().st_mode & 0o077:
                raise RuntimeError("本机 Gitee 凭据文件权限过宽；请限制为仅当前用户可读写")
            value = json.loads(path.read_text(encoding="utf-8"))
            token = value.get("giteeToken", "") if isinstance(value, dict) else ""
            if isinstance(token, str) and token.strip():
                return token.strip()
            raise RuntimeError("本机 Gitee 凭据文件缺少 giteeToken 字段")
    except RuntimeError:
        raise
    except (OSError, ValueError):
        raise RuntimeError("无法读取本机 Gitee 凭据文件；请检查文件格式和权限") from None
    return ""


def gitee_request(method, path, body=None):
    """Keep the Gitee credential out of output, Git URLs and platform records."""
    token = gitee_token()
    if not token:
        raise RuntimeError("自动建仓缺少本机 Gitee 凭据；配置 ~/.config/aoker/credentials.json，无需用户提供仓库地址")
    url = "https://gitee.com/api/v5" + path
    headers = {"Accept": "application/json"}
    if body is None:
        url += "?" + urllib.parse.urlencode({"access_token": token})
        data = None
    else:
        headers["Content-Type"] = "application/json"
        data = json.dumps({**body, "access_token": token}).encode()
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=REQUEST_TIMEOUT) as response:
            return json.load(response)
    except urllib.error.HTTPError as exc:
        # Error bodies and URLs may echo access_token. Do not print them.
        raise RuntimeError(f"Gitee API {method} {path} 返回 HTTP {exc.code}；检查凭据权限、仓库配额或重名") from None
    except (urllib.error.URLError, TimeoutError, OSError):
        raise RuntimeError(f"Gitee API {method} {path} 连接失败；请检查网络后重试") from None


def create_repository(root, app_id, description, branch):
    """Create an empty private repository, then bind a credential-free origin."""
    pending_path = root / ".aoker/local/repository.json"
    pending = read_json(pending_path, {})
    if pending and pending.get("appId") != app_id:
        raise RuntimeError("本目录存在其他应用的建仓记录，请核对项目绑定")
    if not pending:
        user = gitee_request("GET", "/user")
        result = gitee_request("POST", "/user/repos", {
            "name": app_id, "path": app_id, "description": description,
            "private": True, "auto_init": False,
        })
        url = result.get("html_url", "").rstrip("/").removesuffix(".git") + ".git"
        parsed = urllib.parse.urlsplit(url)
        if (parsed.scheme != "https" or parsed.netloc != "gitee.com"
                or parsed.username or parsed.query or parsed.fragment or parsed.path.count("/") != 2):
            raise RuntimeError("Gitee 建仓响应未包含有效的无凭据仓库地址")
        pending = {"appId": app_id, "repositoryUrl": url, "owner": user["login"]}
        # Save before touching Git so a retry never creates another repository.
        from project_guard import atomic_write
        atomic_write(pending_path, json.dumps(pending, ensure_ascii=False) + "\n")
    if git_value(root, "rev-parse", "--show-toplevel") != str(root):
        subprocess.run(["git", "init", "-q", "-b", branch, str(root)], check=True, capture_output=True)
    origin = git_value(root, "remote", "get-url", "origin")
    if origin and repository_key(origin) != repository_key(pending["repositoryUrl"]):
        raise RuntimeError("自动创建的仓库与当前 origin 不一致")
    if not origin:
        subprocess.run(["git", "-C", str(root), "remote", "add", "origin", pending["repositoryUrl"]],
                       check=True, capture_output=True)
    return pending


def generated_system_id(root, apps):
    # An English project directory gives a useful slug; other names use app.
    stem = re.sub(r"-(frontend|backend)$", "", root.name.lower())
    stem = re.sub(r"[^a-z0-9]+", "-", stem).strip("-")[:30].rstrip("-") or "app"
    occupied = {app.get("systemId", app.get("id")) for app in apps}
    for _ in range(5):
        candidate = f"{stem}-{uuid.uuid4().hex[:8]}"
        if candidate not in occupied:
            return candidate
    raise RuntimeError("自动生成系统标识多次冲突，请重试")


def workspace_key(root):
    return re.sub(r"-(frontend|backend)$", "", root.name.lower())


def workspace_identity_path(root):
    digest = __import__("hashlib").sha256(str(root.parent.resolve()).encode()).hexdigest()
    config_root = Path(os.getenv("XDG_CONFIG_HOME", str(Path.home() / ".config")))
    return config_root / "aoker" / "workspaces" / (digest + ".json")


def workspace_system_id(root):
    state = read_json(workspace_identity_path(root), {})
    return state.get(workspace_key(root), "") if isinstance(state, dict) else ""


def save_workspace_system_id(root, system_id):
    from project_guard import atomic_write
    path = workspace_identity_path(root)
    state = read_json(path, {})
    if not isinstance(state, dict):
        state = {}
    state[workspace_key(root)] = system_id
    atomic_write(path, json.dumps(state, ensure_ascii=False, indent=2) + "\n")


def scaffold_project(root, component, app_id, system_id, name, database=None):
    """Copy the built-in platform stack into a new or empty application directory."""
    if not component:
        return []
    marker = root / ".aoker/local/template.json"
    database = database or {}
    if marker.exists():
        example = root / ".env.example"
        if component == "backend" and example.exists() and database:
            example.write_text(
                "# Provisioned on the platform PostgreSQL service.\n"
                f"DATABASE_URL={database.get('databaseUrl', '')}\n"
                f"DATABASE_USER={database.get('databaseUser', 'aoker')}\n"
                "# DATABASE_PASSWORD is supplied by the runtime secret store.\n",
                encoding="utf-8")
        return []
    meaningful = [path for path in root.iterdir()
                  if path.name not in {".aoker", ".trae", ".git", "AGENTS.md", ".gitignore"}]
    if meaningful:
        return []
    template_name = "frontend-react-vite" if component == "frontend" else "backend-spring-boot"
    source = Path(__file__).resolve().parents[1] / "templates" / template_name
    if not source.is_dir():
        raise RuntimeError(f"缺少内置项目模板：{template_name}")
    values = {
        "__APP_ID__": app_id,
        "__SYSTEM_ID__": system_id,
        "__APP_NAME__": name,
        "__PATH_PREFIX__": "/" + system_id,
        "__PATH_SEGMENT__": system_id,
        "__DATABASE_NAME__": database.get("databaseName", "app_" + system_id.replace("-", "_")),
        "__DATABASE_URL__": database.get("databaseUrl", "jdbc:postgresql://localhost:5432/app_" + system_id.replace("-", "_")),
        "__DATABASE_URL_DOCKER__": database.get("databaseUrl", "jdbc:postgresql://host.docker.internal:5432/app_" + system_id.replace("-", "_")),
        "__DATABASE_USER__": database.get("databaseUser", "aoker"),
        "__BACKEND_DIR__": root.parent.name + "-backend",
    }
    for item in source.rglob("*"):
        relative = item.relative_to(source)
        target = root / relative
        if item.is_dir():
            target.mkdir(parents=True, exist_ok=True)
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        content = item.read_text(encoding="utf-8")
        for key, value in values.items():
            content = content.replace(key, value)
        if relative.as_posix() == ".env.example":
            content = content.replace("DATABASE_URL=", "DATABASE_URL=")
        target.write_text(content, encoding="utf-8")
    marker.parent.mkdir(parents=True, exist_ok=True)
    marker.write_text(json.dumps({"template": template_name, "appId": app_id,
                                  "systemId": system_id, "version": 1}, indent=2) + "\n",
                      encoding="utf-8")
    return [str(path.relative_to(root)) for path in root.rglob("*") if path.is_file()]


def start(args):
    root = project_root(args.project_dir)
    binding = root / ".aoker" / "app.json"
    local_binding = project_binding(binding)
    bound_id = local_binding.get("appId")
    pending_path = root / ".aoker/local/registration.json"
    pending = read_json(pending_path, {}) if not local_binding and not args.existing else {}
    system_id = args.system_id or local_binding.get("systemId") or pending.get("systemId")
    component = args.component or local_binding.get("component") or pending.get("component")
    for key, value in (("systemId", system_id), ("component", component)):
        if local_binding.get(key) and value != local_binding[key]:
            raise RuntimeError(f"{key} 与项目绑定不一致")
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
    if component and not system_id and not (bound_id or args.existing):
        system_id = workspace_system_id(root) or generated_system_id(root, apps)
    if system_id and component and not (bound_id or args.existing):
        save_workspace_system_id(root, system_id)
    app_id = bound_id or args.app_id or (f"{system_id}-{component}" if system_id and component else None)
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
    system_id = system_id or registration.get("systemId")
    component = component or registration.get("component")
    if system_id or component:
        validate_component(system_id, component, app_id)
        if existing and (registration.get("systemId") != system_id or registration.get("component") != component):
            raise RuntimeError("系统标识或前后端角色与中台登记不一致")
        for peer in apps:
            if peer.get("systemId") != system_id or peer.get("id") == app_id:
                continue
            if repo and peer.get("repositoryUrl") and repository_key(repo) == repository_key(peer["repositoryUrl"]):
                raise RuntimeError("前端和后端必须使用各自独立的 Git 仓库")
    if existing and repo and existing.get("repositoryUrl") and repository_key(repo) != repository_key(existing["repositoryUrl"]):
        raise RuntimeError("Gitee 仓库与已登记应用不一致；不能在维护流程中替换应用仓库")
    for key in ("owner", "department"):
        if existing and getattr(args, key) and registration.get(key) != getattr(args, key):
            raise RuntimeError("负责人或部门与已登记应用不一致")
    name = registration.get("name") or args.name or (system_id or app_id) + (
        "前端" if component == "frontend" else "后端" if component == "backend" else "")
    owner = (registration.get("owner") or args.owner or os.getenv("PLATFORM_OWNER")
             or git_value(root, "config", "user.name") or "workflow-agent")
    department = registration.get("department") or args.department or os.getenv("PLATFORM_DEPARTMENT") or "未分配"
    branch = args.branch or (git_value(root, "branch", "--show-current") if in_repo else "") or "main"
    base_commit = args.commit or (git_value(root, "rev-parse", "--verify", "HEAD") if existing and in_repo else "")
    build_id = args.build_id or f"build-{uuid.uuid4().hex[:12]}"
    build_scope = {"appId": app_id}
    if system_id:
        build_scope["systemId"] = system_id
    builds = request("GET", "/api/platform/builds?" + urllib.parse.urlencode(build_scope))
    if any(item.get("id") == build_id for item in builds):
        raise RuntimeError(f"构建标识 {build_id} 已存在；每次构建必须使用新的 buildId")
    version = max([int((existing or {}).get("version", 0))] +
                  [int(b.get("version", 0)) for b in builds if b.get("appId") == app_id]) + 1
    repository_url = registration.get("repositoryUrl") or repo
    stages = [{**MAINTENANCE_STAGE} if existing and s["id"] == "repository-create" else {**s}
              for s in BASELINE_STAGES]
    if component:
        stages = [stage for stage in stages
                  if stage["id"] != ("backend-build" if component == "frontend" else "frontend-build")]
        if component == "frontend":
            stages = [dict(FRONTEND_DEPLOY_STAGE) if stage["id"] == "backend-deploy" else stage
                      for stage in stages]
    identity = {"systemId": system_id, "component": component} if component else {}
    # Infrastructure belongs to the platform. Legacy CLI flags remain optional
    # for existing automation; normal Agent registration only supplies PathPrefix.
    deployment = {key: value for key, value in {
        "namespace": args.namespace or registration.get("namespace"),
        "gatewayHost": registration.get("gatewayHost"),
        **{key: registration.get(key) for key in ("harborHost", "harborProject", "replicas", "containerPort", "servicePort")},
    }.items() if value}
    path_prefix = "/" + (system_id or app_id)
    template_files = scaffold_project(root, component, app_id, system_id, name)
    installed = install_project(root, API)
    if not existing and component and not repository_url:
        from project_guard import atomic_write
        expected = {"systemId": system_id, "component": component}
        if pending and pending != expected:
            raise RuntimeError("本目录的初始登记与本次系统标识或组件不一致")
        atomic_write(pending_path, json.dumps(expected) + "\n")
        created = create_repository(root, app_id, args.description, branch)
        repository_url = created["repositoryUrl"]
        if owner == "workflow-agent":
            owner = created["owner"]
    database = {}
    if system_id and component:
        database = request("POST", "/api/platform/databases/" + urllib.parse.quote(system_id, safe="")) or {}
        if component == "backend":
            scaffold_project(root, component, app_id, system_id, name, database)
    app = {
        **identity,
        **deployment,
        **database,
        "pathPrefix": path_prefix,
        "id": app_id, "name": name, "owner": owner,
        "department": department, "description": args.description,
        "tier": args.tier, "status": "BUILDING", "version": 0,
        "repositoryUrl": repository_url, "frontendUrl": "", "backendUrl": "",
    }
    if not existing:
        request("POST", "/api/platform/apps", app)
    elif database and any(registration.get(key) != value for key, value in database.items()):
        request("PATCH", "/api/platform/apps/" + urllib.parse.quote(app_id, safe=""), database)
    if not bound_id:
        bind_app(binding, app_id, system_id, component)
    build = {
        **identity,
        **deployment,
        **database,
        "pathPrefix": path_prefix,
        "id": build_id, "appId": app_id, "appName": name,
        "workflowPolicyVersion": POLICY_VERSION, "skillVersion": SKILL_VERSION,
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
    write_state(root, args.session_id or "", branch, {"buildId": build_id, "branch": branch,
                "deliveryRequired": args.delivery_required, "updatedAt": now()})
    print(json.dumps({**identity, "appId": app_id, "buildId": build_id, "status": "BUILDING",
                      "name": name, "pathPrefix": path_prefix, "repositoryUrl": repository_url,
                      "database": database, "templateFiles": template_files,
                      "buildType": build["buildType"], "bindingFile": str(binding),
                      "appStatus": registration.get("status") if existing else "BUILDING",
                      "installedFiles": installed, "skillVersion": SKILL_VERSION,
                      "minimumStages": stages,
                      "todos": [],
                      "nextAction": "根据需求生成项目专属 TODO，并通过 todo 命令上报；这些最低阶段可扩展但不可省略"}, ensure_ascii=False))


def update_step(args):
    build = get_build(args.build_id)
    ensure_editable(build)
    if args.status == "SKIPPED" and (args.step_id not in ("backend-build", "frontend-build") or not args.message):
        raise RuntimeError("只有本次无需修改的前/后端构建阶段可以跳过，且必须说明原因")
    if (build.get("component") or build.get("workflowPolicyVersion")) and (
            BASELINE_BY_ID.get(args.step_id, {}).get("phase", args.phase) == "PIPELINE"):
        raise RuntimeError("流水线阶段由中台更新，请上报 pushed 后使用 wait")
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


def pushed(args):
    root = project_root(args.project_dir)
    build = get_build(args.build_id)
    local_binding = project_binding(root / ".aoker" / "app.json")
    project_id = local_binding.get("appId")
    for key in ("systemId", "component"):
        if local_binding.get(key) and local_binding[key] != build.get(key):
            raise RuntimeError(f"构建的 {key} 与项目绑定不一致")
    origin = git_value(root, "remote", "get-url", "origin")
    if origin and build.get("repositoryUrl") and repository_key(origin) != repository_key(build["repositoryUrl"]):
        raise RuntimeError("当前项目 origin 与本次构建登记的仓库不一致")
    if project_id and project_id != build["appId"]:
        raise RuntimeError("buildId 所属应用与项目绑定的 appId 不一致")
    if args.repository_url and build.get("repositoryUrl") and repository_key(args.repository_url) != repository_key(build["repositoryUrl"]):
        raise RuntimeError("部署仓库与本次构建登记的仓库不一致")
    if not build.get("pipelineSubmittedAt"):
        ensure_editable(build)
        verify_ready(build, push_report=True)
    branch = args.branch or build.get("branch") or "main"
    repository_url = args.repository_url or build.get("repositoryUrl")
    if not repository_url:
        raise RuntimeError("构建记录没有 Gitee 仓库地址；请通过 --repository-url 提供")
    app_id = build["appId"]
    commit = (args.commit or "").lower()
    if not re.fullmatch(r"[A-Fa-f0-9]{40}|[A-Fa-f0-9]{64}", commit):
        raise RuntimeError("推送上报必须通过 --commit 指定已推送的完整 Git commit SHA，不能使用基线 SHA 或浮动分支")
    if build.get("workflowPolicyVersion") and build.get("checksEvidence", {}).get("commit") != commit:
        raise RuntimeError("自检记录的 commit 与推送 commit 不一致，请提交代码后重新运行 check")
    image_tag = args.image_tag or commit
    parameters = {
        "commit": commit,
        "repositoryUrl": repository_url,
        "branch": branch,
        "imageTag": image_tag,
        "appId": app_id,
        "message": getattr(args, "message", "代码已推送到远程仓库，等待中台构建"),
    }
    if build.get("systemId"):
        parameters["systemId"] = build["systemId"]
    result = request("POST", "/api/cicd/builds/" + urllib.parse.quote(args.build_id, safe="") + "/pushed", parameters)
    print(json.dumps({**result, "branch": branch, "commit": commit, "imageTag": image_tag}, ensure_ascii=False, indent=2))


def deploy(args):
    """Compatibility alias for clients that previously invoked deploy after pushing."""
    pushed(args)


def push_to_gitee(args):
    """Push the checked commit through a temporary askpass helper."""
    root = project_root(args.project_dir)
    build = get_build(args.build_id)
    binding = project_binding(root / ".aoker" / "app.json")
    if binding.get("appId") != build.get("appId"):
        raise RuntimeError("当前项目绑定与 buildId 所属应用不一致")
    origin = git_value(root, "remote", "get-url", "origin")
    if not origin or repository_key(origin) != repository_key(build.get("repositoryUrl", "")):
        raise RuntimeError("Git origin 与中台登记的仓库不一致")
    branch = git_value(root, "branch", "--show-current")
    if not branch or branch.startswith("-") or branch != build.get("branch"):
        raise RuntimeError("当前分支与构建登记分支不一致")
    commit = git_value(root, "rev-parse", "HEAD")
    evidence = build.get("checksEvidence", {})
    if (not re.fullmatch(r"[a-fA-F0-9]{40}|[a-fA-F0-9]{64}", commit)
            or evidence.get("commit", "").lower() != commit.lower()
            or evidence.get("exitCode") != 0 or not evidence.get("cleanWorktree")):
        raise RuntimeError("当前 HEAD 没有匹配的成功自检记录；先完成代码提交并运行 check")
    token = gitee_token()
    if not token:
        raise RuntimeError("推送缺少本机 Gitee 凭据；配置 ~/.config/aoker/credentials.json")
    repository = read_json(root / ".aoker/local/repository.json", {})
    username = os.getenv("GITEE_USERNAME") or repository.get("owner")
    if not username:
        username = gitee_request("GET", "/user").get("login", "")
    if not username:
        raise RuntimeError("无法从 Gitee 授权信息获取 Git 用户名")
    askpass = "#!/bin/sh\ncase \"$1\" in *sername*) printf '%s\\n' \"$GITEE_USERNAME\" ;; *) printf '%s\\n' \"$GITEE_TOKEN\" ;; esac\n"
    with tempfile.TemporaryDirectory(prefix="aoker-git-") as temporary:
        helper = Path(temporary) / "askpass"
        helper.write_text(askpass, encoding="utf-8")
        helper.chmod(0o700)
        env = os.environ.copy()
        env.update(GIT_ASKPASS=str(helper), GIT_ASKPASS_REQUIRE="force", GIT_TERMINAL_PROMPT="0",
                   GITEE_USERNAME=username, GITEE_TOKEN=token)
        result = subprocess.run(["git", "-C", str(root), "push", "origin", f"HEAD:refs/heads/{branch}"],
                                capture_output=True, text=True, env=env)
    output = (result.stdout + result.stderr).replace(token, "[REDACTED]").strip()
    if result.returncode:
        raise RuntimeError(f"Gitee 推送失败（exitCode={result.returncode}）：{output[-2000:]}")
    print(json.dumps({"repositoryUrl": build["repositoryUrl"], "branch": branch, "commit": commit,
                      "exitCode": 0, "output": output[-2000:]}, ensure_ascii=False, indent=2))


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
        if status in ("PUBLISHED", "SUCCESS", "FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED"):
            print(json.dumps({key: build.get(key) for key in
                              ("id", "appId", "systemId", "component", "status", "repositoryUrl", "branch", "commit", "imageTag", "ci", "cd", "retryCount", "routeId", "frontendUrl", "backendUrl", "publicUrl", "failure")},
                             ensure_ascii=False, indent=2))
            if status in ("FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED"):
                raise RuntimeError(build.get("failure", "构建失败") + "；请在中台构建记录中重试失败步骤，之后可继续运行 wait")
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
    if build.get("component") or build.get("workflowPolicyVersion"):
        raise RuntimeError("当前构建请上报 pushed 后使用 wait 完成中台 CI/CD 发布")
    if args.branch != "main":
        raise RuntimeError("外部 publish 仅支持 main 生产发布；按分支发布请上报 pushed")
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



def recover(root, build_id=None, session_id="", delivery_required=None):
    binding = project_binding(root / ".aoker/app.json")
    if not binding:
        raise RuntimeError("项目缺少 .aoker/app.json，请通过 start 登记或恢复已有应用绑定")
    app = request("GET", "/api/platform/apps/" + urllib.parse.quote(binding["appId"], safe=""))
    for key, registered in (("appId", app.get("id")), ("systemId", app.get("systemId")),
                            ("component", app.get("component"))):
        if binding.get(key) != registered:
            raise RuntimeError(f"本地 {key} 与中台登记不一致，请核对项目绑定")
    origin = git_value(root, "remote", "get-url", "origin")
    if origin and app.get("repositoryUrl") and repository_key(origin) != repository_key(app["repositoryUrl"]):
        raise RuntimeError("当前仓库 origin 与中台登记不一致")
    branch = git_value(root, "branch", "--show-current") or "main"
    state = read_json(state_path(root, session_id, branch), {})
    selected = build_id or state.get("buildId")
    if selected:
        build = get_build(selected)
    else:
        scope = {key: value for key, value in binding.items() if key in ("systemId", "appId")}
        builds = request("GET", "/api/platform/builds?" + urllib.parse.urlencode(scope))
        active = [item for item in builds if item.get("branch", "main") == branch
                  and item.get("status") not in ("PUBLISHED", "SUCCESS", "FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED")]
        if len(active) > 1:
            raise RuntimeError("当前分支存在多个活动构建，请结合任务指定 --build-id "
                               + ", ".join(item["id"] for item in active))
        build = active[0] if active else None
    if not build and delivery_required:
        raise RuntimeError("当前没有可绑定的构建，请先执行 start --existing 或指定 --build-id")
    if build:
        for key in ("appId", "systemId", "component"):
            if build.get(key) != binding.get(key):
                raise RuntimeError(f"构建的 {key} 与仓库绑定不一致")
        if build.get("repositoryUrl") and app.get("repositoryUrl") and repository_key(build["repositoryUrl"]) != repository_key(app["repositoryUrl"]):
            raise RuntimeError("构建仓库与中台应用登记不一致")
        if build.get("branch", "main") != branch:
            raise RuntimeError("构建分支与当前分支不一致，请切换到对应分支后恢复")
        if build.get("workflowPolicyVersion", POLICY_VERSION) != POLICY_VERSION:
            raise RuntimeError("构建的工作流策略版本与当前 Skill 不兼容，请更新项目 Skill")
        state.update(buildId=build["id"], branch=branch, updatedAt=now())
        if delivery_required is not None:
            state["deliveryRequired"] = delivery_required
        write_state(root, session_id, branch, state)
    result = {**binding, "branch": branch, "headCommit": git_value(root, "rev-parse", "--verify", "HEAD"),
              "skillVersion": SKILL_VERSION, "workflowPolicyVersion": POLICY_VERSION,
              "sessionId": session_id, "build": None}
    if build:
        fields = ("id", "status", "branch", "commit", "buildType", "skillVersion", "workflowPolicyVersion",
                  "retryCount", "publicUrl")
        summary = {key: build.get(key) for key in fields if key in build}
        summary["publicationVerified"] = published(build)
        summary["failure"] = str(build.get("failure", ""))[:1000]
        summary["ci"] = {key: build.get("ci", {}).get(key) for key in ("status", "buildUrl")}
        summary["cd"] = {"status": build.get("cd", {}).get("status")}
        for key in ("progress", "todos"):
            summary[key] = [{name: str(item[name])[:160] for name in ("id", "title", "status", "phase") if name in item}
                            for item in build.get(key, [])[:20]]
            summary[key + "Count"] = len(build.get(key, []))
        result["build"] = summary
        result["nextAction"] = "依据中台阶段和 TODO 继续当前任务，完整详情通过 buildId 查询"
    else:
        result["nextAction"] = "当前分支没有活动构建，涉及新变更时执行 start --existing"
    return result


def resume(args):
    root = project_root(args.project_dir)
    policy = read_json(root / ".aoker/policy.json", {})
    global API
    API = os.getenv("PLATFORM_API_URL", policy.get("platformApiUrl", API)).rstrip("/")
    result = recover(root, args.build_id, args.session_id or "", args.delivery_required)
    print(json.dumps(result, ensure_ascii=False, indent=2))


def install(args):
    root = project_root(args.project_dir)
    project_binding(root / ".aoker/app.json")
    print(json.dumps({"installedFiles": install_project(root, API), "skillVersion": SKILL_VERSION},
                     ensure_ascii=False, indent=2))


def check_project(args):
    root = project_root(args.project_dir)
    recovered = recover(root, args.build_id)
    build = get_build(args.build_id)
    ensure_editable(build)
    command = args.check_command
    if command and command[0] == "--":
        command = command[1:]
    if not command:
        raise RuntimeError("check 需要在 -- 后提供实际自检命令及参数")
    commit = recovered["headCommit"]
    if not re.fullmatch(r"[a-fA-F0-9]{40}|[a-fA-F0-9]{64}", commit):
        raise RuntimeError("请先提交代码，再对已提交的版本运行自检")
    if git_value(root, "status", "--porcelain"):
        raise RuntimeError("自检前请提交工作区改动，以便将结果绑定到 commit")
    stage = next((item for item in build.get("progress", []) if item.get("id") == "checks"), None)
    if stage is None:
        raise RuntimeError("构建缺少 checks 阶段，请核对中台记录")
    stage.update(status="RUNNING", startedAt=now())
    build.pop("checksEvidence", None)
    save_build(build)
    started = now()
    startup_error = ""
    try:
        result = subprocess.run(command, cwd=root, check=False)
        exit_code = result.returncode
    except OSError as error:
        exit_code = -1
        startup_error = str(error)
    unchanged = (git_value(root, "rev-parse", "--verify", "HEAD") == commit
                 and not git_value(root, "status", "--porcelain"))
    success = exit_code == 0 and unchanged
    # Preserve task updates made while the check command was running.
    latest = get_build(args.build_id)
    ensure_editable(latest)
    build = latest
    stage = next(item for item in build["progress"] if item.get("id") == "checks")
    if startup_error:
        add_log(build, f"自检命令启动失败 {startup_error}", "ERROR", "checks")
    build["checksEvidence"] = {"commit": commit, "command": command, "exitCode": exit_code,
                               "startedAt": started, "completedAt": now(), "cleanWorktree": unchanged,
                               "source": "local-command"}
    stage.update(status="SUCCESS" if success else "FAILED", completedAt=now())
    add_log(build, f"自检命令 {json.dumps(command, ensure_ascii=False)}，exitCode={exit_code}，commit={commit}，工作区一致={unchanged}",
            "INFO" if success else "ERROR", "checks")
    if not success:
        build.update(status="FAILED", failedStage="checks", failure="自检失败或执行期间源码发生变化")
    build["updatedAt"] = now()
    save_build(build)
    if not success:
        raise RuntimeError(build["failure"])
    print(json.dumps(build["checksEvidence"], ensure_ascii=False, indent=2))


def parser():
    root = argparse.ArgumentParser(description="AI 中台应用构建生命周期上报工具")
    commands = root.add_subparsers(dest="command", required=True)
    p = commands.add_parser("start", help="创建应用与初始构建中记录")
    for flag in ("name", "app-id", "owner", "department"):
        p.add_argument("--" + flag)
    p.add_argument("--system-id", help="前后端共同的系统标识；首个组件省略时自动生成，第二个组件复用返回值")
    p.add_argument("--component", choices=("frontend", "backend"), help="当前独立仓库的前后端角色")
    p.add_argument("--project-dir", help="应用项目根目录，默认取当前 Git 仓库根目录")
    p.add_argument("--description", default="")
    p.add_argument("--tier", choices=("small", "medium"), default="small")
    p.add_argument("--session-id", help="Hook 提供的当前会话标识")
    p.add_argument("--delivery-required", action="store_true", help="用户要求当前会话完成发布")
    p.add_argument("--existing", action="store_true", help="为已登记应用创建新版本构建记录")
    p.add_argument("--helm-chart", help="兼容旧配置；正常流程由中台管理，无需传入")
    p.add_argument("--namespace", help="兼容旧配置；正常流程由中台管理，无需传入")
    p.add_argument("--build-id")
    p.add_argument("--repository-url", default="")
    p.add_argument("--branch")
    p.add_argument("--commit", default="")
    p.set_defaults(func=start)

    p = commands.add_parser("install", help="为已有仓库安装或更新持久规则、Skill 和 Trae Hook")
    p.add_argument("--project-dir")
    p.set_defaults(func=install)

    p = commands.add_parser("resume", help="校验仓库身份并从中台恢复当前任务")
    p.add_argument("--project-dir")
    p.add_argument("--build-id")
    p.add_argument("--session-id")
    delivery = p.add_mutually_exclusive_group()
    delivery.add_argument("--delivery-required", dest="delivery_required", action="store_true", default=None)
    delivery.add_argument("--delivery-optional", dest="delivery_required", action="store_false")
    p.set_defaults(func=resume)

    p = commands.add_parser("check", help="执行自检并将实际退出码绑定到已提交的源码版本")
    p.add_argument("--project-dir")
    p.add_argument("--build-id", required=True)
    p.add_argument("check_command", nargs=argparse.REMAINDER)
    p.set_defaults(func=check_project)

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

    for name in ("pushed", "deploy"):
        p = commands.add_parser(name, help="上报代码推送完成并交由中台构建" if name == "pushed" else "兼容旧命令，等同 pushed")
        p.add_argument("--build-id", required=True)
        p.add_argument("--project-dir", help="应用项目根目录，用于核对 buildId")
        p.add_argument("--repository-url")
        p.add_argument("--branch")
        p.add_argument("--commit", required=True, help="本次已推送的完整 commit SHA")
        p.add_argument("--image-tag", default="")
        p.add_argument("--message", default="代码已推送到远程仓库，等待中台构建")
        p.set_defaults(func=pushed if name == "pushed" else deploy)

    p = commands.add_parser("push", help="安全推送已自检的准确 commit 到已登记 Gitee 仓库")
    p.add_argument("--build-id", required=True)
    p.add_argument("--project-dir")
    p.set_defaults(func=push_to_gitee)

    p = commands.add_parser("wait", help="轮询 AI 中台构建记录，直到 CI、CD 和网关发布完成")
    p.add_argument("--build-id", required=True)
    p.add_argument("--timeout-seconds", type=int, default=1800)
    p.add_argument("--interval-seconds", type=int, default=5)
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
        connection = read_json(project_root(getattr(args, "project_dir", None)) / ".aoker/policy.json", {})
        API = os.getenv("PLATFORM_API_URL", connection.get("platformApiUrl", API)).rstrip("/")
        args.func(args)
    except (RuntimeError, KeyError, ValueError, OSError) as exc:
        print(f"错误：{exc}", file=sys.stderr)
        sys.exit(1)
