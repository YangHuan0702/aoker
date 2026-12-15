"""Exercise maintenance/deployment rules without contacting a platform."""
import copy
import importlib.util
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("workflow", Path(__file__).parents[1] / "scripts/platform_workflow.py")
workflow = importlib.util.module_from_spec(spec)
spec.loader.exec_module(workflow)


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
        self.mock = patch.object(workflow, "request", side_effect=self.request)
        self.mock.start()
        self.addCleanup(self.mock.stop)

    def request(self, method, path, body=None):
        if method == "GET":
            return copy.deepcopy([self.app] if path.endswith("apps") else self.builds)
        self.writes.append((method, path, copy.deepcopy(body)))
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
        if args[0] in ("start", "deploy"):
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
        return build

    def deploy(self, build, *extra):
        self.run_command("deploy", "--build-id", build["id"], "--commit", "b" * 40, *extra)
        return next(body for method, path, body in reversed(self.writes) if path.endswith("/ci"))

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
            self.deploy(build)
        self.assertEqual(count, len(self.writes))

    def test_duplicate_id_cannot_overwrite_history(self):
        self.start("--build-id", "build-one")
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.start("--build-id", "build-one")
        self.assertEqual(count, len(self.writes))

    def test_deploy_sends_jenkins_parameters(self):
        build = self.ready()
        first = self.deploy(build)
        self.assertEqual("https://gitee.com/team/demo.git", first["gitUrl"])
        self.assertEqual("feature/csv", first["gitBranch"])
        self.assertEqual("Demo", first["appName"])
        self.assertEqual("b" * 40, first["imageTag"])

    def test_production_requires_explicit_channel_for_feature_branch(self):
        build = self.ready()
        self.assertEqual("feature/csv", self.deploy(build, "--branch", "feature/csv")["gitBranch"])

    def test_deploy_requires_checks_todos_and_final_sha(self):
        build = self.ready()
        build["todos"][0]["status"] = "OPEN"
        with self.assertRaises(RuntimeError):
            self.deploy(build)
        build["todos"][0]["status"] = "DONE"
        build["progress"][0]["status"] = "RUNNING"
        with self.assertRaises(RuntimeError):
            self.deploy(build)
        build["progress"][0]["status"] = "SUCCESS"
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.deploy(build, "--commit", "")
        self.assertEqual(count, len(self.writes))

    def test_completed_or_submitted_build_is_immutable(self):
        build = self.ready()
        for state in (dict(status="PUBLISHED"), dict(status="BUILDING", executorSubmittedAt="now")):
            build.update(state)
            count = len(self.writes)
            with self.assertRaises(RuntimeError):
                self.deploy(build)
            self.assertEqual(count, len(self.writes))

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
