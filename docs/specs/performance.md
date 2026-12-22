# 구매 흐름 측정 환경

> 상태: 구현됨 · 작성일: 2026-12-22 · 최종 갱신일: 2026-12-23

[로드맵 2단계](../roadmap.md#2-측정-환경-구축)의 질문은 “구매가 느려진 순간에 어떤 자원이 사용 중이었나?”다. 한 번의 짧은 S07 실행으로 관찰 경로를 검증한다. 포화점, SLA 및 DB 우열은 3단계에서 반복 측정한다.

## 실행 경계

- 기본 Compose에 측정 전용 파일을 합친다. 한 번에 앱 한 개, 지정한 DB 한 개, Redis 한 개만 사용한다. 로컬 개발 스택과 프로젝트 이름을 구분한다.
- 멱등키·UUID·고객 ID·토큰·실제 경로를 메트릭 라벨로 쓰지 않는다. 실행마다 별도 고객을 만들고 소수의 고정 경로 이름을 쓴다.
- 성능 프로필에서만 별도 포트로 Actuator의 Prometheus 엔드포인트를 연다. DB, Redis, 앱과 관리 포트는 컨테이너 네트워크 안에서 접근한다. Grafana·Prometheus만 호스트 루프백에서 연다.

## 관찰과 판정

1. k6가 일정한 구매 시작률로 상품 목록 → 장바구니 저장 → 주문 → 결제 → 결제 조회를 실행한다. 매번 새 고객으로 15,000원 전액 승인을 요청한다. HTTP 요청률과 구매 시작률을 구분한다.
2. 클라이언트의 지연과 처리량은 Prometheus로 전송한다. 앱의 HTTP·JVM·Tomcat·HikariCP·Redis 지표와 DB 실행 시간·잠금 대기를 같은 Grafana 시간 범위에 배치한다.
3. 조회 결과까지 확인한 구매만 완료로 센다. 실패·타임아웃·누락된 반복은 구분한다. 실행 후 주문별로 [독립 PG 기록](fake-pg.md#3-승인-기록과-대조)과 DB의 거래 ID, 건수, 금액, 주문 상태를 대조한다.
4. 두 DB에서 각각 짧게 실행한다. k6·앱·DB 지표, 대시보드 연결, 주문·승인 일치 중 하나라도 확인하지 못하면 실패한다. 개별 실행 결과는 [실험 기록 원칙](../roadmap.md#실험-기록-방법)에 따라 성능 기준선과 구분한다.

## 실행과 종료

Java 21, Docker Compose v2, Python 3.10 이상이 필요하다. Python 표준 라이브러리를 사용하며 k6 등 측정 도구는 컨테이너로 실행한다. 프로젝트 루트에서 다음을 실행한다.

```bash
python3 performance/lab.py mysql
```

첫 실행은 이미지를 내려받고 앱과 DB를 기동한다. 기본값은 초당 구매 시작 5건, 20초, Fake PG 대기 0ms다. 매번 새 고객 ID를 만들고 초당 일정한 수의 구매를 시작한다. 모든 단계가 성공하면 구매 1건당 HTTP 요청이 5건이다. 실행 경계에서는 목표 반복 수와 실제 시작 수가 한 건 차이 날 수 있다.

출력된 Grafana 링크는 실행 시간 범위를 고정한다. 실행 중에는 [Grafana](http://127.0.0.1:3000)에서 최근 5분을 보고 [Prometheus 수집 상태](http://127.0.0.1:9090/targets)에서 `app`과 `database`를 확인한다. 두 포트는 루프백에만 공개하며 신뢰할 수 있는 로컬 개발 환경을 전제로 한다.

같은 DB로 다시 실행하면 기존 데이터에 새 주문이 쌓인다. 한 번에 한 실험만 실행한다. DB를 바꾸려면 먼저 이전 환경을 종료해 3000·9090 포트를 비운다. `--down`은 해당 측정 프로젝트의 컨테이너와 임시 볼륨을 삭제한다. DB·Prometheus 데이터와 그 데이터에 대한 Grafana 링크가 사라지므로 필요한 자료를 먼저 보관한다.

```bash
python3 performance/lab.py mysql --down
FAKE_PG_DELAY=100ms python3 performance/lab.py postgresql --rate 5 --seconds 20
python3 performance/lab.py postgresql --down
```

실행별로 `performance/results/<실행 ID>/`에 k6의 `summary.json`을 남긴다. 대조와 패널 검증까지 통과하면 실행 조건·검증 건수·대시보드 URL을 담은 `verified.json`도 쓴다. 두 파일은 로컬에 남고 Git에서 제외된다. 실패 시 k6 출력, 수집 대상 상태, 앱·SQL Exporter 로그 순으로 확인한다. 예를 들어 MySQL 실험의 로그는 다음 명령으로 읽는다.

```bash
PERF_DB=mysql docker compose -p payment-lab-mysql -f compose.yaml -f compose.performance.yaml --profile mysql logs app-mysql sql-exporter
```

## 대시보드 읽는 법

| 질문 | 먼저 볼 지표 | 해석 |
| --- | --- | --- |
| 목표만큼 시작했나? | 구매 목표·시작·주문 생성·완료율, HTTP 상태별 요청률 | 시작과 완료는 시차가 있다. `dropped_iterations`와 실패 요청은 k6 요약에서도 확인한다. |
| 어디서 지연됐나? | 구매 p50·p95·p99, API별 HTTP p95, 서버 HTTP p95 | k6는 실행 시작 이후 누적값, 서버는 최근 8초의 히스토그램 추정값이다. 구매 시간에는 각 요청 사이의 처리도 포함된다. |
| 앱이 대기 중인가? | Tomcat 사용 스레드, HikariCP 사용·대기와 풀 상한, 앱 CPU, 힙·비힙, GC 정지 | PG 지연 중에도 DB 트랜잭션을 유지한다. CPU와 풀 대기가 함께 움직이는지 본다. |
| 저장소에서 늦어졌나? | SQL 평균 실행 시간, 잠금 대기, Lettuce 명령별 평균 지연 | SQL은 구매 테이블 관련 누적 실행 시간 증가량을 실행 횟수 증가량으로 나눈 값이다. Redis는 클라이언트에서 관측한다. |

- k6는 [Prometheus remote write](https://grafana.com/docs/k6/latest/results-output/real-time/prometheus-remote-write/)로 1초마다 보낸다. Prometheus는 Spring Boot 관리 포트 `8081`과 SQL Exporter를 2초마다 수집한다. 짧은 커넥션 점유·잠금 대기는 표본 사이에서 빠질 수 있다.
- MySQL은 `performance_schema`의 문장 통계와 InnoDB 행 잠금 대기 수를 사용한다. PostgreSQL은 `pg_stat_statements` 실행 통계와 잠금 대기 중인 세션 수를 사용한다. DB별 지표 정의가 다르므로 절댓값 비교에 주의한다. 두 DB의 관측용 계정·확장은 측정용 DB를 처음 만들 때만 설정된다.
- 시작률은 1 이상, 시간은 최소 10초다. 짧은 실행용으로 가상 사용자 10명을 미리 만들고 최대 50명까지 늘린다. HTTP 요청별 제한은 5초다. 주입기가 포화되면 미실행 반복으로 실패할 수 있다.
- 주문당 한 번의 신규 승인만 허용하는 정상 흐름을 검증한다. [거절 혼합](fake-pg.md#4-실험-시나리오), 재호출, 동시 승인과 포화점 측정은 후속 실험이다. 검증기는 구매 시작 수와 완료 수, 주문과 결제 행, Fake PG 로그를 확인한다. 각 패널의 PromQL에 유한한 값이 함께 있는 시점도 요구한다.

## 검증 명령

```bash
python3 -B -m unittest discover -s performance
./gradlew clean build e2eTest
```

Python 테스트는 누락·중복·거래 ID 및 금액 불일치를 주입한다. 기본 E2E는 업무 포트에 관리 경로가 열리지 않는지 확인한다. 측정 도구까지 연결하는 검증은 위 두 DB별 `lab.py` 실행으로 수행한다.
