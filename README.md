# Payment Playground

상품·장바구니·주문·결제의 최소 API에서 시작해, 대용량 트래픽에서 생기는 문제를 실제로 재현하고 하나씩 해결하는 Spring Boot 실험 프로젝트입니다.

## 현재 범위

트래픽이 거의 없는 환경에서 올바르게 동작하는 최소 API가 목표다. 속도·트래픽 대응 장치는 아직 넣지 않는다. 이 단계가 의도적으로 막지 않는 문제는 [PRD의 알려진 한계](docs/prd.md#8-알려진-한계)에 기록한다.

- `GET /products`, `GET /products/{productId}`: 코드에 고정된 Mock 상품 조회
- `GET /cart`, `POST /cart`: 고객별 장바구니. 변경은 항상 전체 교체이고, 첫 저장 때 주문·결제까지 이어지는 체크아웃 멱등키를 발급한다 (`X-Customer-ID` 헤더, Redis + TTL 30분)
- [주문](docs/specs/order-api.md) `POST /orders`, `GET /orders/{orderId}`로 장바구니를 주문으로 저장하고 현재 상태를 조회한다.
- [결제](docs/specs/payment-api.md) `POST /payments`, `GET /payments/{paymentId}`로 온라인 카드 전액 결제를 시도하고 승인·거절 기록을 조회한다.

`POST /orders`와 `POST /payments`에는 같은 `X-Customer-ID`와 장바구니에서 받은 `Idempotency-Key`를 보낸다. 주문·결제 조회에는 `X-Customer-ID`만 필요하다.

결제 본문에는 주문 응답의 `orderId`, `totalAmount`에 해당하는 `amount`, `method` 값 `ONLINE_CARD`, 가상 `paymentToken` 값 `fake_approve` 또는 `fake_decline`을 각각 한 번씩 보낸다. 같은 이름의 필드가 두 번 나오면 400으로 거절한다. 실제 카드 정보는 사용하지 않는다.

거절과 승인 모두 새 시도라면 201이다. `status`가 `APPROVED`일 때만 주문이 `PAID`가 된다. 승인 후 같은 주문·키·금액으로 다시 요청하면 기존 승인을 200으로 돌려준다. 동시 요청은 아직 중복 승인될 수 있다.

## 기술 스택

- Kotlin, Spring Boot, Java 21
- MySQL 8.4 / PostgreSQL 18: 주문·결제 데이터. 두 DB를 모두 지원한다([ADR-0008](docs/adr/0008-mysql-and-postgresql-instead-of-sqlite.md))
- Flyway: DB별 스키마 마이그레이션 (`src/main/resources/db/migration/{mysql,postgresql}`)
- Redis: 고객별 장바구니를 TTL과 함께 저장
- Docker Compose: 로컬 개발·E2E용 앱·DB·Redis 스택 (`compose.yaml`)
- Gradle Wrapper

## 실행

```bash
./gradlew test    # 단위 테스트. DB·Redis·Docker가 필요 없다.
```

E2E 테스트는 컨테이너로 띄운 앱·DB·Redis에 실제 요청을 보낸다. Docker가 실행 중이어야 하고, MySQL·PostgreSQL 두 스택을 차례로 돌려 각각 수 분이 걸린다([E2E 테스트 명세](docs/specs/e2e-test.md)).

```bash
./gradlew e2eTest          # 두 DB 스택
./gradlew e2eTestMysql     # 한 DB만 (또는 e2eTestPostgresql)
```

로컬 개발은 Docker Compose로 DB와 Redis를 띄운 뒤 `bootRun`한다. 기본 접속 DB는 MySQL이다.

```bash
docker compose --profile mysql up -d mysql redis
./gradlew bootRun
```

PostgreSQL로 띄우려면 `docker compose --profile postgresql up -d postgres redis` 후 접속 정보를 환경 변수로 넘긴다.

```bash
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/payment_playground ./gradlew bootRun
```

[Fake PG](docs/specs/fake-pg.md)의 기본 지연은 0ms다. 500ms 지연을 실험하려면 `./gradlew bootRun --args='--payment-playground.fake-pg.delay=500ms'`로 실행한다. Compose 앱은 `FAKE_PG_DELAY=500ms docker compose --profile postgresql up -d --build`로 실행할 수 있다. PG 응답 대기 중에도 DB 트랜잭션을 유지한다.

앱까지 컨테이너로 띄울 때는 먼저 jar를 만든다. `compose.override.yaml`이 앱 `8080`, MySQL `3306`, PostgreSQL `5432`, Redis `6379` 포트를 연다.

```bash
./gradlew bootJar && docker compose --profile postgresql up -d --build
docker compose --profile postgresql down -v
```

앱이 뜰 때 Flyway가 접속한 DB의 마이그레이션 폴더를 자동 적용한다. Redis 주소는 `REDIS_HOST`, `REDIS_PORT`, 장바구니 TTL은 `PAYMENT_PLAYGROUND_CART_TTL`(기본 `30m`)로 바꾼다.

## 구매 부하와 서버 지표 확인

Java 21, Docker Compose v2, Python 3.10 이상으로 [S07 구매 흐름](docs/specs/performance.md)을 실행한다. k6가 기본 20초 동안 초당 구매 5건을 시작한다. 실행 후 출력된 Grafana 링크에서 구매 지연과 같은 시각의 CPU, DB 커넥션, SQL·Redis 지연을 확인한다.

```bash
python3 performance/lab.py mysql
# 관찰을 마치면 측정용 스택과 임시 볼륨 삭제
python3 performance/lab.py mysql --down
```

PostgreSQL은 두 명령의 `mysql`을 `postgresql`로 바꾼다. 두 환경이 3000·9090 포트를 함께 사용하므로 하나씩 실행한다. 실행별 결과는 `performance/results/`에 저장된다.

### 단일 앱 병목 예비 측정

```bash
python3 -B performance/pilot.py mysql
python3 -B performance/pilot.py postgresql
```

각 명령은 임시 스택에서 30초 워밍업 후 20초씩 구매 부하를 바꾼다. DB별로 하나씩 실행한다. 측정 후 임시 스택은 자동 정리하며 결과는 `performance/results/`에 남긴다. [실행 방법과 판정 기준](docs/specs/baseline.md)을 참고한다.

### 단일 앱 정식 기준선 측정

```bash
python3 -B performance/baseline.py --dry-run
python3 -B performance/baseline.py --smoke
```

첫 명령은 실행 계획만 출력하고 두 번째는 각 DB에서 20초씩 워밍업과 점검을 수행한다. [실행 조건과 결과 해석](docs/specs/baseline.md#정식-측정)을 확인한 뒤 `python3 -B performance/baseline.py`로 정식 측정을 시작한다. 기본 계획은 총 18회이며 부하 실행에만 72분이 걸린다.

## 문서 구조

문서의 역할·갱신 시점·새 기능의 문서화 순서는 [문서 가이드](docs/README.md)를 확인합니다.

- [PRD](docs/prd.md): 현재 제품 범위, 사용자 흐름, 공개 API 수준의 계약과 수용 조건
- [데이터 모델](docs/data-model.md): 공유 영속 모델, 상태·금액 정합성, 민감정보 보존 규칙
- [ADR](docs/adr/): 되돌리기 어려운 기술적 결정과 대안
- [기능 스펙](docs/specs/): 기능별 상세 API·상태·오류·테스트 계약
- [구현 계획](docs/plans/): 구현 직전의 날짜 기반 TDD 실행 계획

## 기능 확장 원칙

문제를 먼저 재현하고, 그 문제를 해결하는 최소 기능만 다음 단계에 추가합니다.

1. 동시 결제·동시 주문 재현 → 락 또는 낙관적 버전, 결제 요청 멱등키
2. 승인 후 되돌림 요구 재현 → 결제 취소(전액)
3. 단일 결제 한계 재현 → 분할 결제, 결제 배분, 부분 취소
4. 실제 비동기 PG/VAN 연동 재현 → `PENDING` 상태, 웹훅 중복 제거, 상태 대사
5. 지연·역순·응답 유실 재현 → 상태 머신, `UNKNOWN`, 대사
6. 작업 처리 실패 재현 → Outbox, 재시도, DLQ
7. 장기 장바구니 요구 재현 → Cart 병합, 고객당 활성 Cart 단일화
