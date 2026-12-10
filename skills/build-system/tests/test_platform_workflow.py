"""Exercise maintenance/deployment rules without contacting a platform."""
import copy
import importlib.util
import io
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("workflow", Path(__file__).parents[1] / "scripts/platform_workflow.py")
workflow = importlib.util.module_from_spec(spec)
spec.loader.exec_module(workflow)


class WorkflowChecks(unittest.TestCase):
    def setUp(self):
        self.app = dict(id="demo", owner="alice", department="dev", status="PUBLISHED", version=3,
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
        if path == "/api/platform/builds":
            self.builds.append(copy.deepcopy(body))
        elif path.startswith("/api/platform/builds/"):
            next(b for b in self.builds if b["id"] == body["id"]).update(copy.deepcopy(body))
        elif path.startswith("/api/platform/apps/"):
            self.app.update(body)
        return {"buildId": (body or {}).get("buildId", "build-check"), "status": "BUILDING"}

    def run_command(self, *args):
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
        self.run_command("deploy", "--build-id", build["id"], "--gateway-host", "apps.local",
                         "--commit", "b" * 40, *extra)
        return next(body for method, path, body in reversed(self.writes) if path == "/api/executor/jobs")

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

    def test_duplicate_id_cannot_overwrite_history(self):
        self.start("--build-id", "build-one")
        count = len(self.writes)
        with self.assertRaises(RuntimeError):
            self.start("--build-id", "build-one")
        self.assertEqual(count, len(self.writes))

    def test_preview_is_stable_and_different_branch_slugs_do_not_collide(self):
        build = self.ready()
        first = self.deploy(build)
        self.assertTrue(first["gatewayPath"].startswith("/preview/demo/"))
        self.assertNotEqual("app-demo", first["routeId"])
        self.assertEqual(first["routeId"], self.deploy(build)["routeId"])
        self.assertNotEqual(first["routeId"], self.deploy(build, "--branch", "feature-csv")["routeId"])

    def test_production_requires_explicit_channel_for_feature_branch(self):
        build = self.ready()
        self.assertEqual("app-demo", self.deploy(build, "--deployment-name", "production")["routeId"])
        # A branch literally named production must still be a preview by default.
        self.assertNotEqual("app-demo", self.deploy(build, "--branch", "production")["routeId"])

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
        build["executorSubmittedAt"] = "now"
        self.run_command("log", "--build-id", build["id"], "--step-id", "checks", "--message", "Verified")
        method, path, event = self.writes[-1]
        self.assertEqual("POST", method)
        self.assertTrue(path.endswith("/events"))
        self.assertEqual("checks", event["stepId"])
        self.assertTrue(event["eventId"])

    def test_failed_maintenance_does_not_offline_live_application(self):
        build = self.ready()
        before = copy.deepcopy(self.app)
        self.run_command("fail", "--build-id", build["id"], "--stage", "checks", "--message", "Test failed")
        self.assertEqual("FAILED", self.builds[-1]["status"])
        self.assertEqual(before, self.app)


if __name__ == "__main__":
    unittest.main()
