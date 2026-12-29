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
from contextlib import contextmanager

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
    if (not row["audit"] or row["completed"] != row["started"] or
            row["orders"] != row["started"] or row["http"] != 5 * row["started"]):
        reasons.append("integrity")
    if row["check_failures"]:
        reasons.append("checks")
    if row["exit_code"] and not reasons:
        reasons.append("k6")
    return reasons


def container_samples(text, k6):
    # docker stats는 터미널 제어 문자와 같은 표본의 재출력도 포함한다.
    values = {f"{role}_{metric}_pct": [] for role in ("k6", "db") for metric in ("cpu", "mem")}
    text = re.sub(r"\x1b\[[0-9;]*[A-Z]", "", text)
    for name, cpu, mem in re.findall(r"([\w.-]+)\s+([\d.]+)%\s+([\d.]+)%$", text, re.MULTILINE):
        role = "k6" if name == k6 else "db"
        values[f"{role}_cpu_pct"].append(float(cpu))
        values[f"{role}_mem_pct"].append(float(mem))
    if not all(values.values()):
        raise ValueError("k6 또는 DB의 자원 표본 없음")
    return values


QUERIES = {
    "heap_mib": 'sum(jvm_memory_used_bytes{area="heap"}) / 1024 / 1024',
    "gc_pause_ms_per_s": '1000 * sum(rate(jvm_gc_pause_seconds_sum[8s]))',
    "app_cpu_pct": "100 * process_cpu_usage",
    "pool_size": "hikaricp_connections_max",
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


def stage(compose, db, directory, rate, seconds, vus=80):
    directory.mkdir()
    run_id = uuid.uuid4().hex
    name = f"k6-{run_id}"
    command = lab.k6_command(compose, directory, run_id, rate, seconds,
                             "--name", name, "-e", f"FIXED_VUS={vus}")
    print(f"{db} {directory.name} · {rate}/s × {seconds}s", flush=True)
    service = "mysql" if db == "mysql" else "postgres"
    db_id = subprocess.check_output([*compose, "ps", "-q", service], text=True).strip()
    stats_command = ["docker", "stats", "--format", "{{.Name}} {{.CPUPerc}} {{.MemPerc}}", name, db_id]
    start = int(time.time())
    with (directory / "k6.log").open("w") as log, subprocess.Popen(
        command, stdout=log, stderr=subprocess.STDOUT,
    ) as load:
        time.sleep(2)
        with (directory / "cpu.log").open("w") as cpu:
            with subprocess.Popen(stats_command, stdout=cpu) as stats:
                try:
                    code = load.wait()
                finally:
                    # docker stats는 일회용 컨테이너가 사라져도 SIGTERM 뒤 대기할 수 있다.
                    stats.kill()
    end = int(time.time())
    time.sleep(3)
    metrics = json.loads((directory / "summary.json").read_text())["metrics"]
    timing = metrics["purchase_duration"]
    result = dict(run_id=run_id, vus=vus, target=rate, seconds=seconds, start=start, end=end, exit_code=code,
                  started=metrics["purchase_started"]["count"], completed=metrics["purchase_completed"]["count"],
                  rate=metrics["purchase_completed"]["rate"], drops=metrics["dropped_iterations"]["count"],
                  p50=timing["med"], p95=timing["p(95)"], p99=timing["p(99)"],
                  orders=metrics["orders_created"]["count"], check_failures=metrics["checks"]["fails"],
                  http=metrics["http_reqs"]["count"], error_rate=metrics["http_req_failed"]["value"],
                  timeouts=metrics["request_timeouts"]["count"], audit=True)
    try:
        lab.audit(compose, db, run_id, start, result["started"])
    except ValueError as error:
        result.update(audit=False, audit_error=str(error))
    result["failures"] = failures(result)
    samples = observe(start, end)
    samples.update(container_samples((directory / "cpu.log").read_text(), name))
    (directory / "samples.json").write_text(json.dumps(samples, indent=2) + "\n")
    result["median"] = {k: statistics.median(v) for k, v in samples.items()}
    result["peak"] = {k: max(v) for k, v in samples.items()}
    (directory / "result.json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"p95 {result['p95']:.1f}ms · 완료 {result['rate']:.2f}/s · 미실행 {result['drops']} · "
          f"풀 대기 최대 {result['peak']['pending']} · {result['failures'] or '통과'}", flush=True)
    return result


PG_DELAY = "100ms"
COMPOSE_FILES = ["-f", "compose.yaml", "-f", "compose.performance.yaml", "-f", "compose.baseline.yaml"]


@contextmanager
def stack(project, db, pool_size=10):
    os.environ.update(PERF_DB=db, FAKE_PG_DELAY=PG_DELAY, CART_TTL="30m", BASELINE_POOL_SIZE=str(pool_size))
    compose = ["docker", "compose", "-p", project, *COMPOSE_FILES, "--profile", db]
    try:
        subprocess.run([*compose, "up", "-d", "--build", "app-" + db, "prometheus",
                        "sql-exporter", "grafana"], check=True)
        address = subprocess.check_output([*compose, "port", "grafana", "3000"], text=True).strip()
        lab.GRAFANA = "http://" + address
        lab.ready()
        series = lab.grafana(lab.PROM + "query", query=QUERIES["pool_size"])["data"]["result"]
        actual = [float(s["value"][1]) for s in series]
        if actual != [pool_size]:
            raise RuntimeError(f"HikariCP 최대 커넥션 수 불일치 — 계획 {pool_size}, 관측 {actual}")
        yield compose
    finally:
        subprocess.run([*compose, "down", "-v"], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("db", choices=["mysql", "postgresql"])
    parser.add_argument("--rates", type=int, nargs="+", default=[10, 50, 100, 80, 90])
    args = parser.parse_args()
    if any(r <= 0 for r in args.rates):
        parser.error("구매 시작률은 양수여야 한다.")
    os.chdir(lab.ROOT)
    project = "pilot-" + uuid.uuid4().hex[:12]
    path = lab.ROOT / "performance" / "results" / (project + "-" + args.db)
    path.mkdir(parents=True)
    print(path, flush=True)
    subprocess.run(["./gradlew", "bootJar"], check=True)
    with stack(project, args.db) as compose:
        warmup = stage(compose, args.db, path / "warmup", 10, 30)
        if not warmup["audit"] or warmup["exit_code"]:
            raise SystemExit("워밍업 검증 실패")
        for index, rate in enumerate(args.rates, start=1):
            result = stage(compose, args.db, path / f"{index:02}-{rate}", rate, 20)
            if not result["audit"] or result["error_rate"] or result["timeouts"]:
                raise SystemExit("결제 또는 HTTP 오류로 측정 중단")


if __name__ == "__main__":
    main()
