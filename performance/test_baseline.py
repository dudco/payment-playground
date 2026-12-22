import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import baseline
import pilot


class FormalBaselineTest(unittest.TestCase):
    def test_default_plan(self):
        plan = baseline.plan([])
        self.assertEqual((plan["warmup"], plan["seconds"], plan["vus"]), (60, 180, 200))
        self.assertCountEqual(plan["cases"], [
            dict(db=db, target=rate, repeat=i)
            for db in ("mysql", "postgresql") for rate in (90, 95, 100) for i in (1, 2, 3)
        ])

    def test_invalid_options(self):
        for argv in (["--rates", "90", "90"], ["--warmup", "59"], ["--vus", "0"], ["--rates", "-1"]):
            with self.subTest(argv=argv), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                baseline.plan(argv)

    @patch("baseline.subprocess.run")
    @patch("baseline.environment", return_value={})
    @patch("pilot.stack")
    @patch("pilot.stage")
    def test_full_plan_with_stubbed_load(self, stage, stack, environment, run):
        def simulate(compose, db, directory, rate, seconds, vus):
            if directory.name == "warmup":
                return dict(failures=["p95"], exit_code=0)
            overloaded = rate > (90 if db == "mysql" else 95)
            return dict(rate=rate, p95=600 if overloaded else 110, p99=650, drops=0,
                        failures=["p95"] if overloaded else [], exit_code=0)

        stage.side_effect = simulate
        with tempfile.TemporaryDirectory() as tmp, patch("baseline.os.chdir"), patch("sys.argv", ["baseline.py"]), \
                patch("lab.ROOT", Path(tmp)), contextlib.redirect_stdout(io.StringIO()):
            baseline.main()
            report = json.loads(next(Path(tmp).rglob("report.json")).read_text())
        self.assertTrue(report["complete"])
        self.assertEqual(report["baseline"], {"mysql": 90, "postgresql": 95})
        self.assertEqual(len(report["runs"]), 18)
        self.assertEqual(stage.call_count, 36)
        self.assertEqual(stack.return_value.__exit__.call_count, 18)
        run.assert_called_once_with(["./gradlew", "bootJar"], check=True)

    def test_only_complete_passing_groups_qualify(self):
        plan = baseline.plan(["--db", "mysql"])
        rows = [dict(case, p99=150, p95=100 + case["repeat"], rate=case["target"],
                     failures=["arrival"] if case["target"] >= 95 and case["repeat"] == 2 else [])
                for case in plan["cases"]]
        report = baseline.summarize(plan, rows)
        self.assertEqual(report["baseline"], {"mysql": 90})
        self.assertEqual(report["groups"][0]["p95"], dict(min=101, median=102, max=103))
        self.assertFalse(baseline.summarize(plan, rows[:-1])["baseline"])
        self.assertFalse(baseline.summarize(plan, rows[:-1] + rows[:1])["baseline"])

    def test_smoke_never_qualifies(self):
        plan = baseline.plan(["--smoke"])
        rows = [dict(case, p99=120, p95=110, rate=90, failures=[]) for case in plan["cases"]]
        self.assertEqual(len(rows), 2)
        self.assertFalse(baseline.summarize(plan, rows)["baseline"])

    @patch("pilot.stage")
    @patch("pilot.stack")
    def test_independent_stacks_and_warmups(self, stack, stage):
        plan = baseline.plan(["--smoke"])
        stack.side_effect = lambda *args: contextlib.nullcontext(["compose"])
        stage.return_value = dict(failures=[], exit_code=0, drops=0)
        with tempfile.TemporaryDirectory() as path:
            for case in plan["cases"]:
                baseline.run_case(Path(path), plan, case)
        self.assertEqual(len({call.args[0] for call in stack.call_args_list}), 2)
        self.assertEqual([call.args[3:] for call in stage.call_args_list],
                         [(10, 20, 200), (90, 20, 200)] * 2)

    @patch("pilot.stage", return_value={"failures": ["arrival"], "exit_code": 0})
    @patch("pilot.stack")
    def test_failed_warmup_cleans_up_before_measurement(self, stack, stage):
        plan = baseline.plan([])
        with tempfile.TemporaryDirectory() as path, self.assertRaises(RuntimeError):
            baseline.run_case(Path(path), plan, plan["cases"][0])
        stage.assert_called_once()
        stack.return_value.__exit__.assert_called_once()

    def test_overload_is_not_a_tool_error(self):
        self.assertFalse(baseline.fatal(dict(exit_code=99, drops=3, failures=["p95", "arrival"])))
        for row in [dict(exit_code=99, drops=0, failures=["p95"]),
                    dict(exit_code=1, drops=1, failures=["arrival"]),
                    dict(exit_code=0, drops=0, failures=["integrity"])]:
            self.assertTrue(baseline.fatal(row))

    def test_container_metrics(self):
        text = "\033[Hk6-run 2.21% 1.00%\ndb 5.40% 43.5%\n\033[Hk6-run 2.21% 1.00% \033[K\n"
        self.assertEqual(pilot.container_samples(text, "k6-run"), {
            "k6_cpu_pct": [2.21], "k6_mem_pct": [1.0], "db_cpu_pct": [5.4], "db_mem_pct": [43.5],
        })
        with self.assertRaises(ValueError):
            pilot.container_samples("", "k6-run")
