"""S07 단일 앱 정식 기준선을 독립된 환경에서 반복 측정한다."""
import argparse
import json
import os
import platform
import statistics
import subprocess
import uuid

import lab
import pilot


def plan(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run", action="store_true", help="실행 계획만 출력")
    parser.add_argument("--smoke", action="store_true", help="DB별 20초 워밍업과 20초 점검 1회")
    parser.add_argument("--db", choices=["mysql", "postgresql"], help="한 DB만 실행")
    parser.add_argument("--rates", nargs="+", type=int, help="초당 구매 수 (기본 90 95 100)")
    parser.add_argument("--pool-size", type=int, choices=[10, 20], default=10, help="HikariCP 최대 커넥션 수 (기본 10)")
    parser.add_argument("--vus", type=int, default=200, help="고정 가상 사용자 수 (기본 200)")
    parser.add_argument("--warmup", type=int, help="워밍업 시간(초), 정식 측정은 최소 60초")
    args = parser.parse_args(argv)
    rates = args.rates or ([90] if args.smoke else [90, 95, 100])
    if min(rates) < 1 or len(set(rates)) != len(rates) or args.vus < 1:
        parser.error("구매 시작률과 VU는 양수이며 시작률은 중복될 수 없다.")
    minimum = 20 if args.smoke else 60
    if args.warmup is not None and args.warmup < minimum:
        parser.error(f"워밍업은 최소 {minimum}초다.")
    dbs = [args.db] if args.db else ["mysql", "postgresql"]
    repeats = 1 if args.smoke else 3
    cases = [dict(db=db, target=rate, repeat=i)
             for i in range(1, repeats + 1) for rate in rates for db in dbs]
    return dict(dry_run=args.dry_run, smoke=args.smoke, pool_size=args.pool_size, vus=args.vus,
                warmup=args.warmup or minimum,
                seconds=20 if args.smoke else 180, cases=cases)


def fatal(row):
    # k6의 종료 코드 99 중 미실행만 발생한 경우는 포화 구간으로 기록한다.
    if row["exit_code"] and not (row["exit_code"] == 99 and row["drops"]):
        return True
    return bool(set(row["failures"]) - {"arrival", "throughput", "p95"})


def run_case(root, config, case):
    db, target = case["db"], case["target"]
    project = "baseline-" + uuid.uuid4().hex[:12]
    path = root / f"{db}-{target}-{case['repeat']}"
    path.mkdir()
    print(f"{path.name} · {project}", flush=True)
    with pilot.stack(project, db, config["pool_size"]) as compose:
        warmup = pilot.stage(compose, db, path / "warmup", 10, config["warmup"], config["vus"])
        # 초기 요청의 지연은 측정값에서 제외하되 워밍업 부하와 거래는 검증한다.
        if warmup["exit_code"] or set(warmup["failures"]) - {"p95"}:
            raise RuntimeError(f"워밍업 실패 — {path} {warmup['failures']}")
        result = pilot.stage(compose, db, path / "measure", target, config["seconds"], config["vus"])
        if fatal(result):
            raise RuntimeError(f"측정 중단 — {path} {result['failures']}")
        return {**case, **result}


def summarize(config, rows):
    complete = [{k: row[k] for k in ("db", "target", "repeat")} for row in rows] == config["cases"]
    groups, baseline = [], {}
    for db, target in sorted({(r["db"], r["target"]) for r in rows}):
        runs = [r for r in rows if (r["db"], r["target"]) == (db, target)]
        passes = sum(not r["failures"] for r in runs)
        group = dict(db=db, target=target, runs=len(runs), passes=passes)
        for metric in ("rate", "p95", "p99"):
            values = [r[metric] for r in runs]
            group[metric] = dict(min=min(values), median=statistics.median(values), max=max(values))
        groups.append(group)
        if complete and not config["smoke"] and passes == len(runs) == 3:
            baseline[db] = target
    return dict(complete=complete, smoke=config["smoke"], pool_size=config["pool_size"],
                baseline=baseline, groups=groups, runs=rows)


def environment(pool_size):
    def output(*command):
        return subprocess.check_output(command, text=True, stderr=subprocess.STDOUT).strip()

    # 전체 Compose 설정에는 DB 접속 정보도 포함되므로 비교할 값만 남긴다.
    services = json.loads(subprocess.check_output(
        ["docker", "compose", *pilot.COMPOSE_FILES, "--profile", "*", "config", "--format", "json"],
        env=dict(os.environ, PERF_DB="mysql", FAKE_PG_DELAY=pilot.PG_DELAY, BASELINE_POOL_SIZE=str(pool_size)),
        text=True,
    ))["services"]
    resources = {name: {k: spec[k] for k in ("image", "cpus", "mem_limit") if k in spec}
                 for name, spec in services.items()}
    app = services["app-mysql"]["environment"]
    pool_key = "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"
    if any(int(services[name]["environment"][pool_key]) != pool_size for name in ("app-mysql", "app-postgresql")):
        raise RuntimeError("실행 계획과 Compose의 최대 커넥션 수가 다름")
    return dict(services=resources, pg_delay=app["PAYMENT_PLAYGROUND_FAKE_PG_DELAY"],
                pool_size=pool_size,
                commit=output("git", "rev-parse", "HEAD"), dirty=bool(output("git", "status", "--porcelain")),
                host=platform.platform(), python=platform.python_version(), java=output("java", "-version"),
                compose=output("docker", "compose", "version"),
                docker=output("docker", "info", "--format",
                              "{{.OperatingSystem}} {{.Architecture}} CPU={{.NCPU}} RAM={{.MemTotal}} {{.ServerVersion}}"))


def save(path, data):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(data, indent=2, ensure_ascii=False, allow_nan=False) + "\n")
    temp.replace(path)


def main():
    config = plan()
    print(json.dumps(config, indent=2), flush=True)
    if config["dry_run"]:
        return
    os.chdir(lab.ROOT)
    mode = "smoke" if config["smoke"] else "baseline"
    root = lab.ROOT / "performance" / "results" / f"{mode}-{uuid.uuid4().hex[:12]}"
    root.mkdir(parents=True)
    print(root, flush=True)
    save(root / "plan.json", dict(config, environment=environment(config["pool_size"])))
    rows = []
    save(root / "report.json", summarize(config, rows))
    subprocess.run(["./gradlew", "bootJar"], check=True)
    for index, case in enumerate(config["cases"], 1):
        print(f"[{index}/{len(config['cases'])}]", end=" ", flush=True)
        rows.append(run_case(root, config, case))
        report = summarize(config, rows)
        save(root / "report.json", report)
    if not config["smoke"]:
        print("세 번 모두 통과한 최고 구매/초", report["baseline"])
    print(root / "report.json")
    if config["smoke"] and any(row["failures"] for row in rows):
        raise SystemExit("점검에서 기준 미달 구간 발견")


if __name__ == "__main__":
    main()
