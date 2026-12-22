"""독립된 임시 스택에서 S07 워밍업과 짧은 부하 구간을 실행한다."""
import argparse
import json
import math
import os
import re
import statistics
import subprocess
import time
import uuid

import lab


def failures(row):
    reasons = []
    if row["p95"] > 500:
        reasons.append("p95")
    if row["error_rate"] >= .001 or row["timeouts"]:
        reasons.append("HTTP")
    if row["drops"] or abs(row["started"] - row["target"] * row["seconds"]) > 1:
        reasons.append("arrival")
    if row["rate"] < row["target"] * .99:
        reasons.append("throughput")
    if not row["audit"] or row["completed"] != row["started"]:
        reasons.append("integrity")
    if row["exit_code"] and not reasons:
        reasons.append("k6")
    return reasons


def cpu_samples(text):
    # docker stats는 터미널 제어 문자와 같은 표본의 재출력도 포함한다.
    values = [float(v) for v in re.findall(r"(\d+(?:\.\d+)?)%$", text, re.MULTILINE)]
    if not values:
        raise ValueError("k6 CPU 표본 없음")
    return values


QUERIES = {
    "app_cpu_pct": "100 * process_cpu_usage",
    "active": "hikaricp_connections_active",
    "pending": "hikaricp_connections_pending",
    "threads": 'tomcat_threads_busy_threads{name="http-nio-8080"}',
    "lock_waiters": "purchase_lock_waiters",
    "acquire_ms": "1000 * rate(hikaricp_connections_acquire_seconds_sum[8s]) / rate(hikaricp_connections_acquire_seconds_count[8s])",
    "hold_ms": "1000 * rate(hikaricp_connections_usage_seconds_sum[8s]) / rate(hikaricp_connections_usage_seconds_count[8s])",
    "sql_ms": '1000 * sum(rate(purchase_sql_total{measure="seconds"}[8s])) / sum(rate(purchase_sql_total{measure="calls"}[8s]))',
    "redis_ms": "1000 * sum(rate(lettuce_seconds_sum[8s])) / sum(rate(lettuce_seconds_count[8s]))",
}


def observe(start, end):
    # 8초 rate 창이 이전 구간의 요청을 포함하지 않도록 앞부분을 제외한다.
    values = {}
    for name, expr in QUERIES.items():
        series = lab.grafana(lab.PROM + "query_range", query=expr, start=start + 9, end=end, step=2)
        samples = [float(v) for s in series["data"]["result"] for _, v in s["values"] if math.isfinite(float(v))]
        if not samples:
            raise ValueError(f"지표가 수집되지 않음 — {name}")
        values[name] = samples
    return values


def stage(compose, db, directory, rate, seconds):
    directory.mkdir()
    run_id = uuid.uuid4().hex
    name = f"k6-{run_id}"
    command = lab.k6_command(compose, directory, run_id, rate, seconds,
                             "--name", name, "-e", "FIXED_VUS=80")
    print(f"{db} {directory.name} · {rate}/s × {seconds}s", flush=True)
    start = int(time.time())
    with (directory / "k6.log").open("w") as log, subprocess.Popen(
        command, stdout=log, stderr=subprocess.STDOUT,
    ) as load:
        time.sleep(2)
        with (directory / "cpu.log").open("w") as cpu:
            with subprocess.Popen(["docker", "stats", "--format", "{{.CPUPerc}}", name], stdout=cpu) as stats:
                try:
                    code = load.wait()
                finally:
                    # docker stats는 일회용 컨테이너가 사라져도 SIGTERM 뒤 대기할 수 있다.
                    stats.kill()
    end = int(time.time())
    time.sleep(3)
    metrics = json.loads((directory / "summary.json").read_text())["metrics"]
    timing = metrics["purchase_duration"]
    result = dict(target=rate, seconds=seconds, start=start, end=end, exit_code=code,
                  started=metrics["purchase_started"]["count"], completed=metrics["purchase_completed"]["count"],
                  rate=metrics["purchase_completed"]["rate"], drops=metrics["dropped_iterations"]["count"],
                  p50=timing["med"], p95=timing["p(95)"], p99=timing["p(99)"],
                  http=metrics["http_reqs"]["count"], error_rate=metrics["http_req_failed"]["value"],
                  timeouts=metrics["request_timeouts"]["count"], audit=True)
    try:
        lab.audit(compose, db, run_id, start, result["started"])
    except ValueError as error:
        result.update(audit=False, audit_error=str(error))
    result["failures"] = failures(result)
    samples = observe(start, end)
    samples["k6_cpu_pct"] = cpu_samples((directory / "cpu.log").read_text())
    (directory / "samples.json").write_text(json.dumps(samples, indent=2) + "\n")
    result["median"] = {k: statistics.median(v) for k, v in samples.items()}
    result["peak"] = {k: max(v) for k, v in samples.items()}
    (directory / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"p95 {result['p95']:.1f}ms · 완료 {result['rate']:.2f}/s · 미실행 {result['drops']} · "
          f"풀 대기 최대 {result['peak']['pending']} · {result['failures'] or '통과'}", flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("db", choices=["mysql", "postgresql"])
    parser.add_argument("--rates", type=int, nargs="+", default=[10, 50, 100, 80, 90])
    args = parser.parse_args()
    if any(r <= 0 for r in args.rates):
        parser.error("구매 시작률은 양수여야 한다.")
    os.chdir(lab.ROOT)
    os.environ.update(PERF_DB=args.db, FAKE_PG_DELAY="100ms")
    project = "pilot-" + uuid.uuid4().hex[:12]
    path = lab.ROOT / "performance" / "results" / (project + "-" + args.db)
    path.mkdir(parents=True)
    compose = ["docker", "compose", "-p", project, "-f", "compose.yaml", "-f", "compose.performance.yaml",
               "-f", "compose.baseline.yaml", "--profile", args.db]
    print(path, flush=True)
    subprocess.run(["./gradlew", "bootJar"], check=True)
    try:
        subprocess.run([*compose, "up", "-d", "--build", "app-" + args.db, "prometheus",
                        "sql-exporter", "grafana"], check=True)
        address = subprocess.check_output([*compose, "port", "grafana", "3000"], text=True).strip()
        lab.GRAFANA = "http://" + address
        lab.ready()
        warmup = stage(compose, args.db, path / "warmup", 10, 30)
        if not warmup["audit"] or warmup["exit_code"]:
            raise SystemExit("워밍업 검증 실패")
        for index, rate in enumerate(args.rates, start=1):
            result = stage(compose, args.db, path / f"{index:02}-{rate}", rate, 20)
            if not result["audit"] or result["error_rate"] or result["timeouts"]:
                raise SystemExit("결제 또는 HTTP 오류로 측정 중단")
    finally:
        subprocess.run([*compose, "down", "-v"], check=True)


if __name__ == "__main__":
    main()
