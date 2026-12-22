"""S07 측정 환경을 띄우고 한 번의 구매 부하와 관측 결과를 검증한다."""
import argparse
import json
import math
import os
import subprocess
import time
import uuid
from pathlib import Path
from urllib.error import URLError
from urllib.parse import urlencode
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
GRAFANA = "http://127.0.0.1:3000"
PROM = "/api/datasources/proxy/uid/lab/api/v1/"


def reconcile(count, rows, events):
    """주문별 거래 ID와 금액을 대조한다. 중복을 집합 변환으로 숨기지 않는다."""
    if not count or len(rows) != count or len(events) != count:
        raise ValueError(f"구매 시작 {count}, DB 행 {len(rows)}, PG 기록 {len(events)}")
    for column in (0, 1, 6):
        if len({row[column] for row in rows}) != count:
            raise ValueError("고객·주문·거래 ID 중복")
    expected = set()
    for _, order, status, total, result, amount, tx in rows:
        if (status, total, result, amount) != ("PAID", "15000", "APPROVED", "15000") or not tx:
            raise ValueError(f"주문 상태 또는 금액 불일치 {order}")
        expected.add((order, tx, int(amount), result))
    actual = {(e["orderId"], e["providerTransactionId"], e["amount"], e["result"]) for e in events}
    if expected != actual:
        raise ValueError(f"승인 불일치 — DB만 {len(expected - actual)}, PG만 {len(actual - expected)}")


def grafana(path, **params):
    with urlopen(GRAFANA + path + "?" + urlencode(params), timeout=5) as response:
        return json.load(response)


def ready():
    for _ in range(90):
        try:
            dashboard = grafana("/api/dashboards/uid/purchase")
            data = grafana(PROM + "query", query="up")["data"]["result"]
            up = {s["metric"]["job"] for s in data if s["value"][1] == "1"}
            if {"app", "database"} <= up:
                return dashboard
        except (URLError, TimeoutError):
            pass
        time.sleep(2)
    raise SystemExit("Grafana 또는 수집 대상 기동 실패. docker compose 로그를 확인한다.")


def verify_panels(board, start, end):
    # Grafana에 실제 등록된 PromQL을 같은 구간에 실행한다.
    panels = board["dashboard"]["panels"]
    common = set(range(start, end + 1))
    for panel in panels:
        for target in panel["targets"]:
            result = grafana(PROM + "query_range", query=target["expr"], start=start, end=end, step=1)
            times = {int(t) for series in result["data"]["result"] for t, v in series["values"]
                     if math.isfinite(float(v))}
            if not times:
                raise ValueError(f"측정값 없음 — {panel['title']} / {target['legendFormat']}")
            common &= times
    if not panels or not common:
        raise ValueError("모든 패널에 공통으로 값이 있는 시각이 없음")
    print(f"Grafana 패널 {len(panels)}개 검증 완료. 공통 시점 {len(common)}개")


def audit(compose, db, run_id, start, count):
    mysql = db == "mysql"
    if mysql:
        client = ["mysql", "sh", "-c", 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql -N -B -u"$MYSQL_USER" "$MYSQL_DATABASE"']
    else:
        client = ["postgres", "psql", "-v", "ON_ERROR_STOP=1", "-U", "payment",
                  "-d", "payment_playground", "-At", "-F", "\t"]
    # run_id는 이 프로세스가 만든 16진수다. 결제 누락도 보이도록 LEFT JOIN을 사용한다.
    query = f"""
        SELECT o.customer_id, {'BIN_TO_UUID(o.id)' if mysql else 'o.id'}, o.status, o.total_amount,
               p.status, p.amount, p.provider_transaction_id
        FROM orders o LEFT JOIN payments p ON p.order_id = o.id
        WHERE o.customer_id LIKE '{run_id}-%';
    """
    output = subprocess.check_output([*compose, "exec", "-T", *client], input=query, text=True)
    rows = [line.split("\t") for line in output.splitlines()]
    logs = subprocess.check_output([*compose, "logs", "--no-color", "--no-log-prefix",
                                    f"--since={start}", "app-" + db], text=True)
    events = [json.loads(line[line.index("{"):]) for line in logs.splitlines() if "payment.fakepg" in line]
    reconcile(count, rows, events)
    print(f"구매 {count}건, DB {len(rows)}건, Fake PG {len(events)}건 일치")


def k6_command(compose, directory, run_id, rate, seconds, *options):
    return [*compose, "run", "--rm", "-T", "--no-deps", "-v", f"{directory}:/results",
            "-e", "K6_SUMMARY_EXPORT=/results/summary.json", "-e", f"RUN_ID={run_id}",
            "-e", f"RATE={rate}", "-e", f"DURATION={seconds}s", *options, "k6"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("db", choices=["mysql", "postgresql"])
    parser.add_argument("--down", action="store_true", help="해당 측정 스택과 임시 볼륨 삭제")
    parser.add_argument("--rate", type=int, default=5, help="초당 구매 시작 목표")
    parser.add_argument("--seconds", type=int, default=20)
    args = parser.parse_args()
    os.chdir(ROOT)
    os.environ["PERF_DB"] = args.db
    os.environ["FAKE_PG_DELAY"] = os.environ.get("FAKE_PG_DELAY") or "0ms"
    compose = ["docker", "compose", "-p", "payment-lab-" + args.db, "-f", "compose.yaml",
               "-f", "compose.performance.yaml", "--profile", args.db]
    if args.down:
        subprocess.run([*compose, "down", "-v"], check=True)
        return
    if args.rate < 1 or args.seconds < 10:
        parser.error("구매 시작률은 초당 1 이상, 측정 시간은 10초 이상 필요함")

    subprocess.run(["./gradlew", "bootJar"], check=True)
    subprocess.run([*compose, "up", "-d", "--build", "app-" + args.db,
                    "prometheus", "sql-exporter", "grafana"], check=True)
    board = ready()
    run_id = uuid.uuid4().hex
    directory = ROOT / "performance" / "results" / run_id
    directory.mkdir(parents=True)
    start = int(time.time())
    print(f"{args.db} · {args.rate}건/초 · {args.seconds}초 · {directory}", flush=True)
    load = subprocess.run(k6_command(compose, directory, run_id, args.rate, args.seconds))
    time.sleep(3)  # 마지막 요청을 포함하는 앱·DB 스크레이프를 기다린다.
    end = int(time.time())
    url = GRAFANA + board["meta"]["url"] + f"?from={start * 1000}&to={end * 1000}"
    print(url, flush=True)
    summary = directory / "summary.json"
    if not summary.exists():
        load.check_returncode()
        raise SystemExit("k6 결과 파일이 생성되지 않음")
    metrics = json.loads(summary.read_text())["metrics"]
    count = metrics["purchase_started"]["count"]
    audit(compose, args.db, run_id, start, count)
    load.check_returncode()
    if count != metrics["purchase_completed"]["count"] or metrics["http_reqs"]["count"] != count * 5:
        raise ValueError("구매 흐름 미완료")
    verify_panels(board, start, end)
    report = dict(db=args.db, target_per_second=args.rate, seconds=args.seconds,
                  pg_delay=os.environ.get("FAKE_PG_DELAY", "0ms"), verified_purchases=count,
                  dashboard=url, start=start, end=end)
    (directory / "verified.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    main()
