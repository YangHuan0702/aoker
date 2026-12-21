"""Exercise maintenance/deployment rules without contacting a platform."""
import copy
import importlib.util
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parents[1] / "scripts"))

spec = importlib.util.spec_from_file_location("workflow", Path(__file__).parents[1] / "scripts/platform_workflow.py")
workflow = importlib.util.module_from_spec(spec)
spec.loader.exec_module(workflow)
import project_guard


class WorkflowChecks(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.project = Path(temporary.name)
        self.binding = self.project / ".aoker/app.json"
        self.app = dict(id="demo", name="Demo", owner="alice", department="dev", status="PUBLISHED", version=3,
                        repositoryUrl="https://gitee.com/team/demo.git", publicUrl="https://apps/demo/")
        self.builds = []
        self.writes = []
        output = patch("sys.stdout", new_callable=io.StringIO)
        output.start()
        self.addCleanup(output.stop)
        config_directory = tempfile.TemporaryDirectory()
        self.addCleanup(config_directory.cleanup)
        config = patch.dict(workflow.os.environ, {"XDG_CONFIG_HOME": config_directory.name})
        config.start()
        self.addCleanup(config.stop)
        self.mock = patch.object(workflow, "request", side_effect=self.request)
        self.mock.start()
        self.addCleanup(self.mock.stop)

    def request(self, method, path, body=None):
        if method == "GET":
            if path.startswith("/api/platform/apps/"):
                return copy.deepcopy(self.app)
            if path.startswith("/api/platform/builds/"):
                build_id = workflow.urllib.parse.unquote(path.rsplit("/", 1)[1])
                return copy.deepcopy(next(build for build in self.builds if build["id"] == build_id))
            if path.startswith("/api/platform/builds?"):
                scope = workflow.urllib.parse.parse_qs(workflow.urllib.parse.urlsplit(path).query)
                return copy.deepcopy([build for build in self.builds
                                      if all(build.get(key) == values[0] for key, values in scope.items())])
            return copy.deepcopy([self.app] if path.endswith("apps") else self.builds)
        self.writes.append((method, path, copy.deepcopy(body)))
        if method == "POST" and path.startswith("/api/platform/databases/"):
            system_id = path.rsplit("/", 1)[1]
            return {"databaseName": "app_" + system_id.replace("-", "_"),
                    "databaseUrl": "jdbc:postgresql://db.internal:5432/app_" + system_id.replace("-", "_"),
                    "databaseUser": "aoker", "databasePasswordEnv": "DATABASE_PASSWORD"}
        if path == "/api/platform/apps":
            self.app = copy.deepcopy(body)
        elif path == "/api/platform/builds":
            self.builds.append(copy.deepcopy(body))
        elif path.startswith("/api/platform/builds/"):
            next(b for b in self.builds if b["id"] == body["id"]).update(copy.deepcopy(body))
        elif path.startswith("/api/platform/apps/"):
            self.app.update(body)
        return {"buildId": (body or {}).get("buildId", "build-check"), "status": "CI_QUEUED"}

    def run_command(self, *args):
        if args[0] in ("start", "pushed", "deploy", "push"):
            args = (*args, "--project-dir", str(self.project))
        parsed = workflow.parser().parse_args(args)
        parsed.func(parsed)

    def start(self, *extra):
        self.run_command("start", "--existing", "--name", "Demo", "--app-id", "demo",
                         "--owner", "alice", "--department", "dev", "--branch", "feature/csv",
                         "--commit", "a" * 40, *extra)

    def ready(self):
        self.start()
        build = self.builds[-1]
        for stage in build["progress"]:
            if stage["phase"] == "AI":
                stage["status"] = "SUCCESS"
        build["todos"] = [dict(id="regression", title="Regression", status="DONE")]
        build["checksEvidence"] = {"commit": "b" * 40}
        return build

    def pushed(self, build, *extra):
        build.setdefault("checksEvidence", {"commit": "b" * 40})
        self.run_command("pushed", "--build-id", build["id"], "--commit", "b" * 40, *extra)
        return next(body for method, path, body in reversed(self.writes) if path.endswith("/pushed"))

    def start_component(self, component="frontend", *extra):
        self.run_command("start", "--system-id", "report", "--component", component,
                         "--name", "Report", "--owner", "alice", "--department", "dev",
                         "--repository-url", f"https://gitee.com/team/report-{component}.git", *extra)
        return self.builds[-1]

    def test_two_repositories_submit_separate_builds_for_one_system(self):
        applications = []

        def platform_request(method, path, body=None):
            if method == "GET" and path.endswith("apps"):
                return copy.deepcopy(applications)
            if method == "POST" and path == "/api/platform/apps":
                applications.append(copy.deepcopy(body))
            return self.request(method, path, body)

        workspace = self.project
        submissions = []
        with patch.object(workflow, "request", side_effect=platform_request):
            for component in ("backend", "frontend"):
                self.project = workspace / component
                self.project.mkdir()
                build = self.start_component(component)
                for stage in build["progress"]:
                    if stage["phase"] == "AI":
                        stage["status"] = "SUCCESS"
                build["todos"] = [dict(id="feature", status="DONE")]
                submissions.append(self.pushed(build, "--image-tag", component + "-v1"))
        self.assertEqual({"report"}, {app["systemId"] for app in applications})
        self.assertEqual({"report-backend", "report-frontend"}, {app["id"] for app in applications})
        self.assertEqual(2, len({build["id"] for build in self.builds}))
        self.assertEqual(["report-backend", "report-frontend"], [item["appId"] for item in submissions])
        self.assertEqual(["report-backend", "report-frontend"], [item["appId"] for item in submissions])
        self.assertEqual(["report", "report"], [item["systemId"] for item in submissions])
        self.assertEqual(["backend-v1", "frontend-v1"], [item["imageTag"] for item in submissions])
        self.assertNotEqual(submissions[0]["repositoryUrl"], submissions[1]["repositoryUrl"])

    def test_start_installs_portable_rules_skill_and_hooks(self):
        self.start_component()
        self.assertTrue((self.project / "AGENTS.md").is_file())
        config = json.loads((self.project / ".trae/hooks.json").read_text())
        self.assertEqual({"SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse", "Stop"}, set(config["hooks"]))
        installed = self.project / ".trae/skills/system-build/scripts/platform_workflow.py"
        result = subprocess.run([sys.executable, str(installed), "--help"], capture_output=True)
        self.assertEqual(0, result.returncode, result.stderr)
        policy = json.loads((self.project / ".aoker/policy.json").read_text())
        self.assertEqual(workflow.POLICY_VERSION, policy["workflowPolicyVersion"])
        self.assertNotIn("token", json.dumps(policy).lower())

    def test_install_preserves_existing_rules_and_mixed_hooks_idempotently(self):
        (self.project / "AGENTS.md").write_text("# Team rules\nUse Python.\n")
        directory = self.project / ".trae"
        directory.mkdir()
        hooks = {"version": 1, "hooks": {"PreToolUse": [{"matcher": "Edit", "hooks": [
            {"command": "team-tool"}, {"command": project_guard.GUARD_COMMAND}]}]}}
        (directory / "hooks.json").write_text(json.dumps(hooks))
        project_guard.install_project(self.project, workflow.API)
        first = {path.relative_to(self.project): path.read_bytes() for path in self.project.rglob("*") if path.is_file()}
        project_guard.install_project(self.project, workflow.API)
        second = {path.relative_to(self.project): path.read_bytes() for path in self.project.rglob("*") if path.is_file()}
        self.assertEqual(first, second)
        self.assertTrue((self.project / "AGENTS.md").read_text().startswith("# Team rules\nUse Python."))
        groups = json.loads((directory / "hooks.json").read_text())["hooks"]["PreToolUse"]
        self.assertEqual({"command": "team-tool"}, groups[0]["hooks"][0])
        self.assertEqual("Edit", groups[0]["matcher"])

    def test_install_rejects_credential_urls_before_writing_project_files(self):
        for address in ("https://user:secret@platform.example", "https://:secret@platform.example",
                        "https://platform.example?token=secret"):
            with self.assertRaisesRegex(RuntimeError, "PLATFORM_API_URL"):
                project_guard.install_project(self.project, address)
            self.assertEqual([], list(self.project.iterdir()))

    def test_new_session_recovers_unique_platform_task_without_local_hint(self):
        build = self.start_component()
        recovered = workflow.recover(self.project, session_id="new-chat")
        self.assertEqual(build["id"], recovered["build"]["id"])
        self.assertEqual([], recovered["build"]["todos"])
        self.assertEqual([], [write for write in self.writes if write[0] == "PATCH"])

    def test_sessions_keep_separate_builds_and_new_session_requires_selection(self):
        first = self.start_component("frontend", "--session-id", "one")
        second = self.start_component("frontend", "--session-id", "two")
        self.assertEqual(first["id"], workflow.recover(self.project, session_id="one")["build"]["id"])
        self.assertEqual(second["id"], workflow.recover(self.project, session_id="two")["build"]["id"])
        with self.assertRaisesRegex(RuntimeError, "多个活动构建"):
            workflow.recover(self.project, session_id="new")
        selected = workflow.recover(self.project, second["id"], "new")
        self.assertEqual(second["id"], selected["build"]["id"])

    def test_recovery_revalidates_hint_against_platform_identity(self):
        build = self.start_component("frontend", "--session-id", "one")
        build["appId"] = "other"
        with self.assertRaisesRegex(RuntimeError, "appId"):
            workflow.recover(self.project, session_id="one")

    def test_hook_reinjects_context_for_new_chat_and_each_tool(self):
        build = self.start_component()
        with patch.dict(sys.modules, {"platform_workflow": workflow}):
            for event in ("SessionStart", "UserPromptSubmit", "PreToolUse", "PostToolUse"):
                result = project_guard.hook({"cwd": str(self.project), "session_id": "new-chat",
                                             "hook_event_name": event, "tool_name": "RunCommand",
                                             "tool_input": {"command": "secret-value"},
                                             "tool_response": {"exitCode": 0, "output": "secret-value"}})
                context = result["hookSpecificOutput"]["additionalContext"]
                self.assertEqual(event, result["hookSpecificOutput"]["hookEventName"])
                self.assertIn(build["id"], context)
                self.assertIn("SKILL.md", context)
                self.assertNotIn("secret-value", context)
        state = project_guard.read_json(project_guard.state_path(self.project, "new-chat", "main"))
        self.assertEqual("RunCommand", state["lastTool"]["toolName"])
        self.assertNotIn("secret-value", json.dumps(state))

    def test_stop_hook_applies_only_to_explicit_delivery_and_accepts_verified_publication(self):
        build = self.start_component("frontend", "--session-id", "delivery", "--delivery-required")
        payload = dict(cwd=str(self.project), session_id="delivery", hook_event_name="Stop")
        with patch.dict(sys.modules, {"platform_workflow": workflow}):
            self.assertEqual("block", project_guard.hook(payload)["decision"])
            workflow.recover(self.project, build["id"], "delivery", False)
            self.assertEqual({}, project_guard.hook(payload))
            workflow.recover(self.project, build["id"], "delivery", True)
            build.update(status="PUBLISHED", ci={"status": "SUCCESS"}, cd={"status": "SUCCESS"})
            next(stage for stage in build["progress"] if stage["id"] == "gateway-publish")["status"] = "SUCCESS"
            self.assertEqual({}, project_guard.hook(payload))

    def test_deploy_rejects_evidence_for_another_commit(self):
        build = self.ready()
        build["checksEvidence"] = {"commit": "c" * 40}
        with self.assertRaisesRegex(RuntimeError, "自检记录"):
            self.pushed(build)
        self.assertFalse(any(path.endswith("/pushed") for _, path, _ in self.writes))

    def test_check_records_real_exit_code_and_committed_revision(self):
        subprocess.run(["git", "init", "-q", "-b", "feature/csv", str(self.project)], check=True)
        build = self.ready()
        subprocess.run(["git", "-C", str(self.project), "add", "."], check=True)
        subprocess.run(["git", "-C", str(self.project), "-c", "user.name=Test", "-c", "user.email=test@example.com",
                        "commit", "-qm", "initial"], check=True)
        self.run_command("check", "--project-dir", str(self.project), "--build-id", build["id"],
                         "--", sys.executable, "-c", "print('checked')")
        saved = self.builds[-1]
        self.assertEqual(0, saved["checksEvidence"]["exitCode"])
        self.assertEqual(workflow.git_value(self.project, "rev-parse", "HEAD"), saved["checksEvidence"]["commit"])
        self.assertTrue(saved["checksEvidence"]["cleanWorktree"])
        with self.assertRaisesRegex(RuntimeError, "自检失败"):
            self.run_command("check", "--project-dir", str(self.project), "--build-id", build["id"],
                             "--", sys.executable, "-c", "raise SystemExit(7)")
        self.assertEqual(7, self.builds[-1]["checksEvidence"]["exitCode"])
        self.assertEqual("FAILED", self.builds[-1]["status"])

    def test_delivery_requires_an_existing_task(self):
        build = self.start_component()
        build["status"] = "PUBLISHED"
        with self.assertRaisesRegex(RuntimeError, "没有可绑定的构建"):
            workflow.recover(self.project, session_id="empty-chat", delivery_required=True)

    def test_check_rejects_dirty_source_and_detects_changes_during_command(self):
        subprocess.run(["git", "init", "-q", "-b", "feature/csv", str(self.project)], check=True)
        build = self.ready()
        source = self.project / "app.txt"
        source.write_text("committed")
        subprocess.run(["git", "-C", str(self.project), "add", "."], check=True)
        subprocess.run(["git", "-C", str(self.project), "-c", "user.name=Test", "-c", "user.email=test@example.com",
                        "commit", "-qm", "initial"], check=True)
        source.write_text("dirty")
        with self.assertRaisesRegex(RuntimeError, "提交工作区"):
            self.run_command("check", "--project-dir", str(self.project), "--build-id", build["id"],
                             "--", sys.executable, "-c", "pass")
        source.write_text("committed")
        with self.assertRaisesRegex(RuntimeError, "源码发生变化"):
            self.run_command("check", "--project-dir", str(self.project), "--build-id", build["id"],
                             "--", sys.executable, "-c", "from pathlib import Path; Path('app.txt').write_text('changed')")
        evidence = self.builds[-1]["checksEvidence"]
        self.assertEqual(0, evidence["exitCode"])
        self.assertFalse(evidence["cleanWorktree"])
        self.assertEqual("FAILED", self.builds[-1]["status"])

    def test_check_preserves_task_updates_during_command(self):
        subprocess.run(["git", "init", "-q", "-b", "feature/csv", str(self.project)], check=True)
        build = self.ready()
        subprocess.run(["git", "-C", str(self.project), "add", "."], check=True)
        subprocess.run(["git", "-C", str(self.project), "-c", "user.name=Test", "-c", "user.email=test@example.com",
                        "commit", "-qm", "initial"], check=True)
        run = subprocess.run

        def execute(command, *args, **kwargs):
            if command[0] == sys.executable:
                self.builds[-1]["todos"].append(dict(id="concurrent", title="Concurrent task", status="DONE"))
            return run(command, *args, **kwargs)

        with patch.object(workflow.subprocess, "run", side_effect=execute):
            self.run_command("check", "--project-dir", str(self.project), "--build-id", build["id"],
                             "--", sys.executable, "-c", "pass")
        self.assertIn("concurrent", [todo["id"] for todo in self.builds[-1]["todos"]])

    def test_build_history_is_scoped_by_system_and_app(self):
        with patch.object(workflow, "request", side_effect=self.request) as api:
            self.start_component()
        api.assert_any_call("GET", "/api/platform/builds?appId=report-frontend&systemId=report")

    def test_component_binding_and_stages_survive_maintenance(self):
        for component in ("frontend", "backend"):
            with self.subTest(component=component):
                if self.binding.exists():
                    self.binding.unlink()
                build = self.start_component(component)
                self.assertEqual({"appId": f"report-{component}", "systemId": "report",
                                  "component": component}, json.loads(self.binding.read_text()))
                stages = {stage["id"] for stage in build["progress"]}
                self.assertIn(f"{component}-build", stages)
                self.assertIn(f"{component}-deploy", stages)
                other = "backend" if component == "frontend" else "frontend"
                self.assertNotIn(f"{other}-build", stages)
                self.run_command("start", "--existing")
                self.assertEqual("report", self.builds[-1]["systemId"])
                self.assertEqual(component, self.builds[-1]["component"])
                self.assertEqual("maintenance", self.builds[-1]["buildType"])

    def test_component_deploy_uses_independent_image_name(self):
        build = self.start_component()
        for stage in build["progress"]:
            if stage["phase"] == "AI":
                stage["status"] = "SUCCESS"
        build["todos"] = [dict(id="page", status="DONE")]
        parameters = self.pushed(build)
        self.assertEqual("report-frontend", parameters["appId"])
        self.assertEqual("https://gitee.com/team/report-frontend.git", parameters["repositoryUrl"])

    def test_component_identity_cannot_be_changed(self):
        self.start_component()
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.run_command("start", "--existing", "--component", "backend")
        with self.assertRaises(RuntimeError):
            self.run_command("start", "--existing", "--system-id", "other")
        self.assertEqual(count, len(self.writes))

    def test_components_require_different_repositories(self):
        self.app.update(id="report-backend", systemId="report", component="backend",
                        repositoryUrl="https://gitee.com/team/report-frontend.git")
        with self.assertRaises(RuntimeError):
            self.start_component()
        self.assertEqual([], self.writes)
        self.assertFalse(self.binding.exists())

    def test_component_requires_system_and_consistent_app_id(self):
        for extra in (("--component", "frontend"),
                      ("--component", "frontend", "--system-id", "report", "--app-id", "wrong"),
                      ("--component", "frontend", "--system-id", "r" * 50)):
            with self.subTest(extra=extra), self.assertRaises(RuntimeError):
                self.run_command("start", "--name", "Report", "--owner", "alice", "--department", "dev", *extra)
        self.assertEqual([], self.writes)

    def test_component_reports_path_prefix_without_inventing_infrastructure(self):
        with patch.dict(workflow.os.environ, {"PLATFORM_GATEWAY_HOST": "apps.internal"}):
            build = self.start_component("backend")
        self.assertEqual("/report", build["pathPrefix"])
        self.assertEqual("/report", self.app["pathPrefix"])
        for field in ("helmChart", "namespace", "gatewayHost", "routeId", "serviceUri"):
            self.assertNotIn(field, build)
            self.assertNotIn(field, self.app)

    def test_maintenance_inherits_jenkins_cd_settings_and_ignores_legacy_chart(self):
        self.start_component("backend")
        self.app.update(helmChart="/charts/report-backend", namespace="apps", gatewayHost="apps.internal",
                        containerPort=9090, servicePort=80, replicas=2, harborProject="library")
        self.run_command("start", "--existing")
        self.assertNotIn("helmChart", self.builds[-1])
        self.assertEqual(9090, self.builds[-1]["containerPort"])
        self.assertEqual(80, self.builds[-1]["servicePort"])
        self.assertEqual(2, self.builds[-1]["replicas"])
        self.assertEqual("library", self.builds[-1]["harborProject"])
        self.assertEqual("apps", self.builds[-1]["namespace"])
        self.assertEqual("apps.internal", self.builds[-1]["gatewayHost"])

    def test_new_component_autogenerates_identity_repository_and_metadata(self):
        def gitee(method, path, body=None):
            if path == "/user":
                return {"login": "alice"}
            self.assertEqual("POST", method)
            self.assertEqual("/user/repos", path)
            self.assertTrue(body["private"])
            self.assertFalse(body["auto_init"])
            return {"html_url": "https://gitee.com/alice/" + body["path"]}

        with patch.object(workflow, "gitee_request", side_effect=gitee) as api:
            self.run_command("start", "--component", "backend")
        build = self.builds[-1]
        system_id = build["systemId"]
        self.assertRegex(system_id, r"^[a-z0-9-]+-[a-f0-9]{8}$")
        self.assertEqual(system_id + "-backend", build["appId"])
        self.assertEqual("/" + system_id, build["pathPrefix"])
        self.assertTrue(build["appName"])
        self.assertTrue(build["owner"])
        self.assertTrue(build["department"])
        self.assertEqual(2, api.call_count)
        self.assertEqual(build["repositoryUrl"], workflow.git_value(self.project, "remote", "get-url", "origin"))
        self.assertEqual(system_id, json.loads(self.binding.read_text())["systemId"])
        self.assertIn("/.aoker/local/", (self.project / ".gitignore").read_text())
        self.assertNotIn("helmChart", build)

    def test_start_uses_fixed_template_and_provisions_application_database(self):
        self.run_command("start", "--system-id", "demo-system", "--component", "backend",
                         "--repository-url", "https://gitee.com/team/demo-system-backend.git")
        build = self.builds[-1]
        self.assertTrue((self.project / "pom.xml").is_file())
        self.assertTrue((self.project / "Dockerfile").is_file())
        self.assertTrue((self.project / "src/main/java/com/aoker/app/Application.java").is_file())
        self.assertIn("app_demo_system", (self.project / "src/main/resources/application.yml").read_text())
        self.assertIn("POST", [method for method, path, _ in self.writes if path == "/api/platform/databases/demo-system"])
        self.assertEqual("backend-spring-boot", json.loads(
            (self.project / ".aoker/local/template.json").read_text())["template"])
        self.assertEqual("/demo-system", build["pathPrefix"])

    def test_sibling_component_reuses_generated_system_id_without_prompt(self):
        workspace = self.project
        backend = workspace / "demo-backend"
        frontend = workspace / "demo-frontend"
        backend.mkdir()
        frontend.mkdir()
        self.project = backend
        self.run_command("start", "--component", "backend", "--repository-url", "https://gitee.com/team/demo-backend.git")
        backend_build = self.builds[-1]
        self.project = frontend
        self.run_command("start", "--component", "frontend", "--repository-url", "https://gitee.com/team/demo-frontend.git")
        frontend_build = self.builds[-1]
        self.assertEqual(backend_build["systemId"], frontend_build["systemId"])
        self.assertTrue((frontend / "package.json").is_file())
        self.assertTrue((frontend / "Dockerfile").is_file())
        self.assertIn("base: '/" + backend_build["systemId"] + "/'",
                      (frontend / "vite.config.ts").read_text())

    def test_template_install_copies_fixed_templates_to_user_skill(self):
        self.start_component("frontend")
        installed = self.project / ".trae/skills/system-build/templates"
        self.assertTrue((installed / "frontend-react-vite/package.json").is_file())
        self.assertTrue((installed / "backend-spring-boot/pom.xml").is_file())

    def test_automatic_registration_failure_reuses_generated_system_and_repository(self):
        gitee = patch.object(workflow, "gitee_request", side_effect=[
            {"login": "alice"}, {"html_url": "https://gitee.com/alice/new-backend"}])
        with gitee as api:
            def fail_registration(method, path, body=None):
                if method == "POST" and path == "/api/platform/apps":
                    raise RuntimeError("platform offline")
                return self.request(method, path, body)
            with patch.object(workflow, "request", side_effect=fail_registration):
                with self.assertRaisesRegex(RuntimeError, "platform offline"):
                    self.run_command("start", "--component", "backend")
            expected = json.loads((self.project / ".aoker/local/registration.json").read_text())
            self.run_command("start", "--component", "backend")
            self.assertEqual(2, api.call_count)
        self.assertEqual(expected["systemId"], self.builds[-1]["systemId"])
        self.assertEqual("https://gitee.com/alice/new-backend.git", self.builds[-1]["repositoryUrl"])

    def test_missing_gitee_credentials_never_posts_empty_repository_registration(self):
        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": ""}):
            with self.assertRaisesRegex(RuntimeError, "本机 Gitee 凭据"):
                self.run_command("start", "--component", "backend")
        self.assertEqual([], self.writes)
        self.assertFalse(self.binding.exists())

    def test_existing_origin_skips_repository_api_and_defaults_metadata(self):
        subprocess.run(["git", "init", "-q", "-b", "main", str(self.project)], check=True)
        subprocess.run(["git", "-C", str(self.project), "remote", "add", "origin",
                        "https://gitee.com/alice/report-backend.git"], check=True)
        with patch.object(workflow, "gitee_request") as api:
            self.run_command("start", "--system-id", "report", "--component", "backend")
        api.assert_not_called()
        self.assertEqual("https://gitee.com/alice/report-backend.git", self.builds[-1]["repositoryUrl"])

    def test_gitee_transport_authentication_and_error_redaction(self):
        secret = "test-gitee-credential"
        response = io.StringIO('{"html_url":"https://gitee.com/alice/report"}')
        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": secret}), patch.object(
                workflow.urllib.request, "urlopen", return_value=response) as send:
            workflow.gitee_request("POST", "/user/repos", {"name": "report", "private": True})
        outgoing = send.call_args.args[0]
        self.assertEqual("https://gitee.com/api/v5/user/repos", outgoing.full_url)
        self.assertEqual(secret, json.loads(outgoing.data)["access_token"])
        self.assertTrue(json.loads(outgoing.data)["private"])
        error = workflow.urllib.error.HTTPError("https://gitee.com?access_token=" + secret, 403,
                                               "forbidden", {}, io.BytesIO(secret.encode()))
        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": secret}), patch.object(
                workflow.urllib.request, "urlopen", side_effect=error):
            with self.assertRaisesRegex(RuntimeError, "HTTP 403") as failure:
                workflow.gitee_request("GET", "/user")
        self.assertNotIn(secret, str(failure.exception))

    def test_gitee_token_loads_from_private_per_user_config(self):
        secret = "local-gitee-secret"
        config_root = self.project / "user-config"
        config = config_root / "aoker/credentials.json"
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({"giteeToken": secret}))
        config.chmod(0o600)
        response = io.StringIO('{"login":"alice"}')
        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": "", "XDG_CONFIG_HOME": str(config_root)}), \
                patch.object(workflow.urllib.request, "urlopen", return_value=response) as send:
            self.assertEqual({"login": "alice"}, workflow.gitee_request("GET", "/user"))
        self.assertIn(secret, send.call_args.args[0].full_url)

    @unittest.skipIf(workflow.os.name == "nt", "POSIX file mode is not available on Windows")
    def test_gitee_token_rejects_group_or_world_readable_config(self):
        config_root = self.project / "user-config"
        config = config_root / "aoker/credentials.json"
        config.parent.mkdir(parents=True)
        config.write_text('{"giteeToken":"local-secret"}')
        config.chmod(0o644)
        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": "", "XDG_CONFIG_HOME": str(config_root)}):
            with self.assertRaisesRegex(RuntimeError, "权限过宽"):
                workflow.gitee_token()

    def test_push_uses_temporary_askpass_and_only_publishes_checked_commit(self):
        build = self.start_component("backend")
        subprocess.run(["git", "init", "-q", "-b", "main", str(self.project)], check=True)
        subprocess.run(["git", "-C", str(self.project), "remote", "add", "origin",
                        build["repositoryUrl"]], check=True)
        (self.project / "README.md").write_text("checked\n")
        subprocess.run(["git", "-C", str(self.project), "add", "README.md"], check=True)
        subprocess.run(["git", "-C", str(self.project), "-c", "user.name=Test", "-c",
                        "user.email=test@example.com", "commit", "-qm", "checked"], check=True)
        commit = workflow.git_value(self.project, "rev-parse", "HEAD")
        build["branch"] = "main"
        build["checksEvidence"] = {"commit": commit, "exitCode": 0, "cleanWorktree": True}
        secret = "test-gitee-token-do-not-leak"
        captured = {}
        actual_run = subprocess.run

        def fake_push(command, **kwargs):
            if "push" not in command:
                return actual_run(command, **kwargs)
            captured["command"] = command
            captured["env"] = kwargs["env"]
            helper = Path(kwargs["env"]["GIT_ASKPASS"])
            captured["helper"] = helper.read_text()
            self.assertTrue(helper.exists())
            return subprocess.CompletedProcess(command, 0, "pushed\n", "")

        with patch.dict(workflow.os.environ, {"GITEE_TOKEN": secret}), patch.object(
                workflow, "gitee_request", return_value={"login": "alice"}), patch.object(
                workflow.subprocess, "run", side_effect=fake_push):
            self.run_command("push", "--build-id", build["id"])
        self.assertIn(f"HEAD:refs/heads/main", captured["command"])
        self.assertEqual(secret, captured["env"]["GITEE_TOKEN"])
        self.assertNotIn(secret, captured["helper"])
        self.assertNotIn(secret, json.dumps(captured["command"]))
        self.assertFalse(Path(captured["env"]["GIT_ASKPASS"]).exists())

    def test_push_rejects_commit_without_matching_check(self):
        build = self.start_component("backend")
        subprocess.run(["git", "init", "-q", "-b", "main", str(self.project)], check=True)
        subprocess.run(["git", "-C", str(self.project), "remote", "add", "origin",
                        build["repositoryUrl"]], check=True)
        (self.project / "README.md").write_text("unchecked\n")
        subprocess.run(["git", "-C", str(self.project), "add", "README.md"], check=True)
        subprocess.run(["git", "-C", str(self.project), "-c", "user.name=Test", "-c",
                        "user.email=test@example.com", "commit", "-qm", "unchecked"], check=True)
        build["branch"] = "main"
        build["checksEvidence"] = {"commit": "0" * 40, "exitCode": 0, "cleanWorktree": True}
        with patch.object(workflow.subprocess, "run", wraps=subprocess.run) as run:
            with self.assertRaisesRegex(RuntimeError, "成功自检记录"):
                self.run_command("push", "--build-id", build["id"])
            self.assertFalse(any("push" in call.args[0] for call in run.call_args_list))

    def test_maintenance_preserves_active_release_and_history(self):
        before = copy.deepcopy(self.app)
        self.start()
        self.start()
        self.assertEqual(before, self.app)
        self.assertEqual([4, 5], [b["version"] for b in self.builds])
        self.assertNotEqual(self.builds[0]["id"], self.builds[1]["id"])
        self.assertEqual("a" * 40, self.builds[0]["baseCommit"])
        self.assertEqual("", self.builds[0]["commit"])
        self.assertIn("repository-inspect", [s["id"] for s in self.builds[0]["progress"]])

    def test_new_project_and_later_maintenance_share_app_identity(self):
        self.run_command("start", "--name", "Second", "--app-id", "second", "--owner", "bob", "--department", "dev")
        self.assertEqual({"appId": "second"}, json.loads(self.binding.read_text()))
        self.run_command("start")
        self.assertEqual(["initial", "maintenance"], [b["buildType"] for b in self.builds])
        self.assertEqual(["second", "second"], [b["appId"] for b in self.builds])
        self.assertEqual(2, len({b["id"] for b in self.builds}))
        self.assertEqual(1, sum(path == "/api/platform/apps" for _, path, _ in self.writes))

    def test_old_checkout_recovers_binding_from_ssh_origin(self):
        subprocess.run(["git", "init", "-q", "-b", "feature/csv", str(self.project)], check=True)
        subprocess.run(["git", "-C", str(self.project), "remote", "add", "origin", "git@gitee.com:team/demo.git"], check=True)
        self.run_command("start", "--existing")
        self.assertEqual("demo", json.loads(self.binding.read_text())["appId"])
        self.assertEqual("feature/csv", self.builds[0]["branch"])
        self.assertEqual(self.app["repositoryUrl"], self.builds[0]["repositoryUrl"])

    def test_multiple_apps_in_legacy_repo_require_explicit_choice(self):
        other = {**self.app, "id": "other"}
        with patch.object(workflow, "request", return_value=[self.app, other]) as api:
            with self.assertRaises(RuntimeError):
                self.run_command("start", "--existing", "--repository-url", self.app["repositoryUrl"])
            api.assert_called_once_with("GET", "/api/platform/apps")
        self.assertFalse(self.binding.exists())

    def test_unresolved_maintenance_and_conflicting_identity_do_not_write(self):
        with self.assertRaises(RuntimeError):
            self.run_command("start", "--existing", "--app-id", "unknown")
        self.assertFalse(self.binding.exists())
        self.binding.parent.mkdir()
        self.binding.write_text('{"appId":"unknown"}')
        with self.assertRaises(RuntimeError):
            self.run_command("start", "--app-id", "demo")
        with self.assertRaises(RuntimeError):
            self.run_command("start")
        self.assertEqual([], self.writes)

    def test_deploy_rejects_other_projects_build(self):
        build = self.ready()
        self.binding.write_text('{"appId":"other"}')
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.pushed(build)
        self.assertEqual(count, len(self.writes))

    def test_duplicate_id_cannot_overwrite_history(self):
        self.start("--build-id", "build-one")
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.start("--build-id", "build-one")
        self.assertEqual(count, len(self.writes))

    def test_pushed_reports_commit_and_push_log_without_ci_call(self):
        build = self.ready()
        first = self.pushed(build)
        self.assertEqual("https://gitee.com/team/demo.git", first["repositoryUrl"])
        self.assertEqual("feature/csv", first["branch"])
        self.assertEqual("demo", first["appId"])
        self.assertEqual("b" * 40, first["imageTag"])
        self.assertEqual("b" * 40, first["commit"])
        self.assertIn("推送", first["message"])
        self.assertFalse(any(path.endswith("/ci") for _, path, _ in self.writes))

    def test_production_requires_explicit_channel_for_feature_branch(self):
        build = self.ready()
        self.assertEqual("feature/csv", self.pushed(build, "--branch", "feature/csv")["branch"])

    def test_deploy_requires_checks_todos_and_final_sha(self):
        build = self.ready()
        build["todos"][0]["status"] = "OPEN"
        with self.assertRaises(RuntimeError):
            self.pushed(build)
        build["todos"][0]["status"] = "DONE"
        build["progress"][0]["status"] = "RUNNING"
        with self.assertRaises(RuntimeError):
            self.pushed(build)
        build["progress"][0]["status"] = "SUCCESS"
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.pushed(build, "--commit", "")
        self.assertEqual(count, len(self.writes))

    def test_completed_or_submitted_build_is_immutable(self):
        build = self.ready()
        for state in (dict(status="PUBLISHED"), dict(status="BUILDING", pipelineSubmittedAt="now")):
            build.update(state)
            count = len(self.writes)
            with self.assertRaises(RuntimeError):
                self.run_command("step", "--build-id", build["id"], "--step-id", "requirements", "--status", "SUCCESS")
            self.assertEqual(count, len(self.writes))

    def test_push_handoff_does_not_patch_frozen_record_on_repeated_report(self):
        build = self.ready()
        build.update(status="CI_PENDING", pipelineSubmittedAt="now")
        count = len(self.writes)
        self.pushed(build)
        self.assertEqual(["POST"], [method for method, _, _ in self.writes[count:]])
        self.assertTrue(self.writes[-1][1].endswith("/pushed"))

    def test_push_report_accepts_push_stage_pending(self):
        build = self.ready()
        next(stage for stage in build["progress"] if stage["id"] == "gitee-push")["status"] = "TODO"
        self.pushed(build)
        self.assertTrue(self.writes[-1][1].endswith("/pushed"))

    def test_wait_only_reads_build_until_platform_completion(self):
        build = self.ready()
        pending = copy.deepcopy(build)
        pending.update(status="CI_PENDING")
        published = copy.deepcopy(build)
        published.update(status="PUBLISHED", ci={"status": "SUCCESS"}, cd={"status": "SUCCESS"})
        next(stage for stage in published["progress"] if stage["id"] == "gateway-publish")["status"] = "SUCCESS"
        with patch.object(workflow, "get_build", side_effect=[pending, published]) as get_build, patch.object(workflow.time, "sleep") as sleep:
            self.run_command("wait", "--build-id", build["id"])
        self.assertEqual(2, get_build.call_count)
        sleep.assert_called_once_with(5)

    def test_wait_reports_pipeline_failure_and_platform_retry(self):
        build = self.ready()
        for status in ("CI_FAILED", "CD_FAILED", "GATEWAY_FAILED"):
            build.update(status=status, failure="Test failure")
            with self.assertRaisesRegex(RuntimeError, "中台构建记录中重试"):
                self.run_command("wait", "--build-id", build["id"])

    def test_legacy_deploy_alias_only_reports_push(self):
        build = self.ready()
        self.run_command("deploy", "--build-id", build["id"], "--commit", "b" * 40)
        self.assertTrue(self.writes[-1][1].endswith("/pushed"))

    def test_log_appends_event_without_replacing_build(self):
        build = self.ready()
        self.run_command("log", "--build-id", build["id"], "--step-id", "checks", "--message", "Verified")
        method, path, event = self.writes[-1]
        self.assertEqual("PATCH", method)
        self.assertTrue(path.startswith("/api/platform/builds/"))
        self.assertEqual("Verified", event["logs"][-1]["message"])

    def test_failed_maintenance_does_not_offline_live_application(self):
        build = self.ready()
        before = copy.deepcopy(self.app)
        self.run_command("fail", "--build-id", build["id"], "--stage", "checks", "--message", "Test failed")
        self.assertEqual("FAILED", self.builds[-1]["status"])
        self.assertEqual(before, self.app)


if __name__ == "__main__":
    unittest.main()
