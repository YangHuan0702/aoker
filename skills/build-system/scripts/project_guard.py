#!/usr/bin/env python3
"""Install persistent project instructions and adapt Trae lifecycle hooks."""

import argparse
import hashlib
import json
import os
import sys
import tempfile
import urllib.parse
from pathlib import Path

SKILL_VERSION = "1.4.0"
POLICY_VERSION = 1
BEGIN = "<!-- aoker:system-build -->"
END = "<!-- /aoker:system-build -->"
GUARD_COMMAND = "python .trae/skills/system-build/scripts/project_guard.py hook"
RULE = """## AI 中台应用工作流

新建时必须使用 `.trae/skills/system-build/templates/` 的固定 React/Vite 前端和 Java 21 Spring Boot/PostgreSQL 后端模板，Agent 自动生成系统名称、systemId、appId 和 PathPrefix，通过 Gitee API 创建独立私有仓库。
禁止向用户询问、确认或让用户选择技术栈/框架/语言/项目模板、systemId、仓库构建方式或仓库地址、Gitee 仓库归属、网关路由名称、Kubernetes、Helm、命名空间、集群或部署地址；按内置模板和自动化流程直接执行。
首个组件启动时自动生成 systemId 并保存到共同工作区；另一个组件从工作区读取同一个 ID，不能再次向用户询问。
start 自动调用中台为应用创建共享 PostgreSQL 服务中的独立数据库，并把非敏感连接 URL 和用户名写入模板；数据库密码通过运行环境 Secret 注入。
缺少负责人或部门时使用环境/登记信息及默认值，不阻塞生成代码。前后端复用同一个 systemId。
用户端只生成代码、Dockerfile、自检、推送和上报 PathPrefix；中台自动处理全部部署与路由配置。
涉及本项目开发、维护、构建或发布时，读取 `.trae/skills/system-build/SKILL.md`。
严格禁止向用户询问或要求确认技术栈、框架、语言、模板、systemId、Gitee 仓库创建/构建/归属/地址、数据库连接、网关路由名称或 Kubernetes/Helm/命名空间/集群/chart/部署配置；必须直接采用已分发的固定模板并运行自动化流程。不得把技术实现选项转换成澄清问题。
从 `.aoker/app.json` 读取应用绑定，从 `.aoker/policy.json` 读取连接与工作流版本。
每次开始任务、恢复压缩后的上下文或开启新对话时，执行
`python .trae/skills/system-build/scripts/platform_workflow.py resume --project-dir .`。
有 Hook 提供的 sessionId 时附加 `--session-id <sessionId>`，根据返回的当前构建、阶段、TODO 和错误继续工作。
多个候选构建时，结合当前任务明确选择 `--build-id`。新变更通过 `start --existing` 创建构建。
按 Skill 上报实际阶段、TODO 和日志，自检使用 `check` 记录命令结果和 commit。
代码推送后使用 `pushed` 上报 commit 和推送日志，随后每 5 秒用 `wait` 读取对应 buildId 的构建记录。
CI、CD、网关发布和失败重试由中台执行，以对应构建的 CI、CD 和网关结果判定完成。
后续失败时提示用户在中台构建记录中重试失败步骤，再继续轮询。
用户明确要求完成发布时，将当前会话通过 `--session-id <sessionId> --delivery-required` 绑定到构建。
用户暂停发布或缩小任务范围时，执行 `resume --session-id <sessionId> --delivery-optional` 更新完成条件。
"""


def atomic_write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, mode="w", encoding="utf-8", delete=False) as stream:
        temporary = Path(stream.name)
        stream.write(text)
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def read_json(path, default=None):
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return default


def state_path(root, session_id, branch):
    key = "session:" + session_id if session_id else "branch:" + branch
    digest = hashlib.sha256(key.encode()).hexdigest()
    return root / ".aoker/local" / (digest + ".json")


def write_state(root, session_id, branch, state):
    atomic_write(state_path(root, session_id, branch), json.dumps(state, ensure_ascii=False, indent=2) + "\n")


def install_project(root, api):
    """Plan the installation first, preserving user-authored rules and hooks."""
    address = urllib.parse.urlsplit(api)
    if (address.scheme not in ("http", "https") or not address.hostname
            or address.username is not None or address.password is not None or address.query or address.fragment):
        raise RuntimeError("PLATFORM_API_URL 需为不含凭据和查询参数的 HTTP(S) 地址")
    source = Path(__file__).resolve().parents[1]
    destination = root / ".trae/skills/system-build"
    agents_path = root / "AGENTS.md"
    agents = agents_path.read_text(encoding="utf-8") if agents_path.exists() else ""
    block = BEGIN + "\n" + RULE + END
    if BEGIN in agents:
        if agents.count(BEGIN) != 1 or agents.count(END) != 1 or agents.index(END) < agents.index(BEGIN):
            raise RuntimeError("AGENTS.md 中的 Aoker 管理区块不完整，请修复后运行 install")
        start = agents.index(BEGIN)
        finish = agents.index(END) + len(END)
        agents = agents[:start] + block + agents[finish:]
    else:
        agents = agents.rstrip() + ("\n\n" if agents.strip() else "") + block + "\n"
    rule_path = root / ".trae/rules/aoker.md"
    if rule_path.exists() and BEGIN not in rule_path.read_text(encoding="utf-8"):
        raise RuntimeError(".trae/rules/aoker.md 已有自定义内容，请合并后运行 install")
    hook_path = root / ".trae/hooks.json"
    config = read_json(hook_path, {"version": 1, "hooks": {}})
    if not isinstance(config, dict) or config.get("version", 1) != 1 or not isinstance(config.get("hooks"), dict):
        raise RuntimeError(".trae/hooks.json 需要有效的 version 1 配置")
    config["version"] = 1
    for event in ("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Stop"):
        groups = config["hooks"].setdefault(event, [])
        if not isinstance(groups, list):
            raise RuntimeError("Hook 事件配置必须为数组")
        # Update only this adapter's command, keeping other commands in mixed groups.
        for group in groups:
            group["hooks"] = [hook for hook in group.get("hooks", [])
                              if hook.get("command") != GUARD_COMMAND]
        groups[:] = [group for group in groups if group.get("hooks")]
        entry = {"hooks": [{"type": "command", "command": GUARD_COMMAND, "timeout": 15}]}
        if event == "Stop":
            entry["loop_limit"] = 3
        groups.append(entry)
    policy_path = root / ".aoker/policy.json"
    policy = read_json(policy_path, {})
    if not isinstance(policy, dict):
        raise RuntimeError(".aoker/policy.json 必须为 JSON 对象")
    policy.update(skillVersion=SKILL_VERSION, workflowPolicyVersion=POLICY_VERSION, platformApiUrl=api)
    files = {agents_path: agents, rule_path: "---\nalwaysApply: true\n---\n\n" + block + "\n",
             hook_path: json.dumps(config, ensure_ascii=False, indent=2) + "\n",
             policy_path: json.dumps(policy, ensure_ascii=False, indent=2) + "\n"}
    for relative in ("SKILL.md", "scripts/platform_workflow.py", "scripts/project_guard.py"):
        files[destination / relative] = (source / relative).read_text(encoding="utf-8")
    for template in (source / "templates").rglob("*"):
        if template.is_file():
            relative = template.relative_to(source)
            files[destination / relative] = template.read_text(encoding="utf-8")
    ignore = root / ".gitignore"
    ignored = ignore.read_text(encoding="utf-8") if ignore.exists() else ""
    if "/.aoker/local/" not in ignored.splitlines():
        files[ignore] = ignored.rstrip() + "\n/.aoker/local/\n"
    for path, content in files.items():
        atomic_write(path, content)
    return [str(path.relative_to(root)) for path in files]


def published(build):
    return (build.get("status") == "PUBLISHED" and build.get("ci", {}).get("status") == "SUCCESS"
            and build.get("cd", {}).get("status") == "SUCCESS"
            and any(step.get("id") == "gateway-publish" and step.get("status") == "SUCCESS"
                    for step in build.get("progress", [])))


def hook(payload):
    # The project Hook's cwd belongs to its own project, including multi-root workspaces.
    import platform_workflow as workflow

    root = Path(payload.get("cwd") or os.getcwd()).resolve()
    event = payload.get("hook_event_name")
    session = payload.get("session_id", "")
    if event not in ("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Stop"):
        return {}
    context = RULE + "\n" + json.dumps({"sessionId": session}, ensure_ascii=False)
    try:
        policy = read_json(root / ".aoker/policy.json", {})
        workflow.API = os.getenv("PLATFORM_API_URL", policy.get("platformApiUrl", workflow.API)).rstrip("/")
        workflow.REQUEST_TIMEOUT = 3
        recovery = workflow.recover(root, session_id=session)
        context += "\n" + json.dumps(recovery, ensure_ascii=False)
        if event == "PostToolUse":
            # Store observations without copying tool arguments, output, or credentials.
            branch = recovery.get("branch", "")
            state = read_json(state_path(root, session, branch), {})
            response = payload.get("tool_response")
            observation = {"toolUseId": payload.get("tool_use_id"), "toolName": payload.get("tool_name"),
                           "time": workflow.now()}
            if isinstance(response, dict) and isinstance(response.get("exitCode"), int):
                observation["exitCode"] = response["exitCode"]
            state["lastTool"] = observation
            write_state(root, session, branch, state)
        if event == "Stop":
            state = read_json(state_path(root, session, recovery.get("branch", "")), {})
            build = recovery.get("build") or {}
            if (state.get("deliveryRequired") and build
                    and build.get("status") not in ("FAILED", "CI_FAILED", "CD_FAILED", "GATEWAY_FAILED")
                    and not build.get("publicationVerified", False)):
                return {"decision": "block", "reason": "当前会话要求完成发布，请继续处理中台构建。\n" + context}
            return {}
    except (RuntimeError, ValueError, KeyError, OSError) as error:
        context += "\n恢复状态失败，请执行 resume 排查并向用户报告实际阻塞原因。\n" + str(error)
        if event == "Stop":
            return {}
    return {"hookSpecificOutput": {"hookEventName": event, "additionalContext": context}}


def main():
    parser = argparse.ArgumentParser(description="Trae AI 中台工作流适配器")
    parser.add_argument("command", choices=("hook",))
    parser.parse_args()
    try:
        result = hook(json.load(sys.stdin))
    except (ValueError, TypeError) as error:
        # A malformed harness event should produce a visible diagnostic.
        print(str(error), file=sys.stderr)
        return 1
    print(json.dumps(result, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
