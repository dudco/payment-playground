# E2E 테스트 명세

> 상태: 구현됨 · 작성일: 2026-10-16 · 최종 갱신일: 2026-12-23

> [ADR-0008](../adr/0008-mysql-and-postgresql-instead-of-sqlite.md)(MySQL·PostgreSQL 두 DB 지원)과 [ADR-0009](../adr/0009-test-environments.md)(단위 테스트와 E2E 두 단계)를 바탕으로, 컨테이너로 띄운 앱에 실제 HTTP 요청을 보내 상품·장바구니·주문·결제 흐름을 확인하는 E2E 테스트를 정의한다. 지금까지 사람이 `bootRun`·`curl`·`redis-cli`로 하던 수동 확인을 대체한다.

## 1. 범위

- 대상: [상품 조회](product-api.md), [장바구니](cart-api.md), [주문](order-api.md), [결제](payment-api.md)의 사용자 흐름과 Redis·RDB 저장 결과, [Fake PG](fake-pg.md)의 승인·거절 기록. 같은 시나리오를 MySQL 스택과 PostgreSQL 스택에서 각각 돌린다.
- 범위 밖: 성능·부하 측정(별도 스펙), 동시 요청 재현(동시성 단계), 개별 요청의 형식 검증과 오류 매핑(단위 테스트에서 확인한다).

E2E는 단위 테스트로는 확인할 수 없는 것만 본다. 단위 테스트는 DB와 Redis를 쓰지 않고 호출과 인자까지만 확인한다([ADR-0009](../adr/0009-test-environments.md)).

- 실제 앱 이미지가 운영 설정(환경 변수)으로 DB·Redis에 붙어 뜨는가. 앱이 뜬 것 자체가 그 DB의 Flyway 마이그레이션 적용과 스키마 검증(`ddl-auto=validate`) 통과의 증거다.
- 실제 Redis의 동작: JSON 저장 형식, TTL 설정과 만료.
- 실제 DB의 동작: 저장 후 재조회(시각 정밀도, 지연 로딩), 마이그레이션이 만든 제약.
- 여러 저장소에 걸친 흐름: 장바구니(Redis) → 주문(DB) → 장바구니 삭제(Redis).

## 2. 실행 환경

저장소 루트의 Compose 파일은 실행 목적에 따라 조합한다.

- `compose.yaml`: 서비스·자원·설정 정의. E2E는 이 파일만 사용하고 [측정 환경](performance.md)은 여기에 `compose.performance.yaml`을 합친다. 호스트 포트를 열지 않는다.
- `compose.override.yaml`: 로컬 개발용으로 `127.0.0.1`에 호스트 포트(앱 `8080`, MySQL `3306`, PostgreSQL `5432`, Redis `6379`)만 연다. `docker compose` 명령을 `-f` 없이 실행하면 자동으로 합쳐진다. E2E는 `compose.yaml`만 지정해 띄우므로 로컬 개발 스택과 포트가 겹치지 않는다.

DB는 Compose 프로필로 고른다. 한 번에 한 프로필만 켠다.

| 프로필 | 뜨는 서비스 |
| --- | --- |
| `mysql` | `app-mysql`, `mysql`, `redis` |
| `postgresql` | `app-postgresql`, `postgres`, `redis` |

`app-mysql`과 `app-postgresql`은 YAML 앵커로 같은 정의(이미지·자원·JVM 설정)를 공유하고, DB 접속 환경 변수와 의존 서비스만 다르다. `redis`에는 프로필을 붙이지 않아 항상 뜬다.

| 서비스 | 이미지 | 자원 상한 | 고정 설정 |
| --- | --- | --- | --- |
| `app-mysql`, `app-postgresql` | 저장소 `Dockerfile`로 빌드(`bootJar` 결과 복사, 베이스는 Eclipse Temurin 21 JRE의 정확한 패치 버전 태그) | `cpus: 2`, `mem_limit: 1g` | JVM `-Xms512m -Xmx512m -XX:+UseG1GC`, Hikari `maximum-pool-size=10`, 장바구니 TTL `PAYMENT_PLAYGROUND_CART_TTL=${CART_TTL:-30m}` |
| `mysql` | `mysql:8.4`(정확한 패치 버전 태그) | `cpus: 2`, `mem_limit: 1g` | `max_connections=100`, `innodb_buffer_pool_size=256M`, 격리 수준 기본값(REPEATABLE READ), DB·사용자 `payment_playground`/`payment` |
| `postgres` | `postgres:18.6` | `cpus: 2`, `mem_limit: 1g` | `max_connections=100`, `shared_buffers=256MB`, 격리 수준 기본값(READ COMMITTED), DB·사용자 `payment_playground`/`payment` |
| `redis` | `redis:7.4`(정확한 패치 버전 태그) | `cpus: 1`, `mem_limit: 256m` | 영속화 끔(`--save "" --appendonly no`) |

- 앱은 자기 DB와 `redis`의 헬스체크(`mysqladmin ping`, `pg_isready`, `redis-cli ping`)가 통과한 뒤 뜬다.
- 앱의 DB·Redis 접속 정보는 환경 변수로 넘긴다([ADR-0008](../adr/0008-mysql-and-postgresql-instead-of-sqlite.md)).
- 두 DB의 버퍼 메모리(`innodb_buffer_pool_size`, `shared_buffers`)를 같은 크기로 맞춰, 이후 두 DB 비교가 자원 차이로 흐려지지 않게 한다.
- 정확한 패치 버전 태그는 구현 계획에서 확인해 고정한다. 바꿀 때는 이 표를 함께 고친다.
- 로컬 개발 예: `docker compose --profile mysql up -d mysql redis` 후 `./gradlew bootRun`(기본 접속이 MySQL), 또는 `docker compose --profile postgresql up -d`로 앱까지 컨테이너로 띄운다.

## 3. Gradle 구성

- 소스셋 `src/e2eTest/kotlin`, 패키지 `io.github.dudco.paymentplayground.e2e`. E2E 테스트는 특정 클래스가 아니라 HTTP·Redis·DB와 앱 로그를 확인하므로 [코드 컨벤션](../conventions.md) 5장의 "대상 클래스와 같은 패키지" 대신 이 패키지 하나에 둔다. 앱의 `src/main` 타입을 import하지 않는다. 테스트 의존성(JUnit, Jackson, 두 JDBC 드라이버, Lettuce)은 기존 테스트 클래스패스를 이어받고, `org.testcontainers:testcontainers`만 추가한다.
- 태스크
  - `e2eTestMysql`, `e2eTestPostgresql`: 같은 E2E 테스트를 시스템 속성(`e2e.db=mysql|postgresql`)만 바꿔 실행한다. `bootJar`에 의존한다.
  - `e2eTest`: 위 두 태스크를 차례로 실행한다(MySQL 먼저). 한쪽이 실패해도 다른 쪽을 돌린다.
  - 셋 모두 `check`·`build`·`test`에는 연결하지 않는다.
- 실행: `./gradlew e2eTest`(두 DB), 한 DB만 볼 때는 `./gradlew e2eTestMysql`. Docker가 실행 중이어야 한다.

## 4. 테스트 하네스

- 테스트 시작 시 Testcontainers `ComposeContainer`가 `compose.yaml`을 `e2e.db`에 해당하는 프로필로 띄운다(`COMPOSE_PROFILES` 환경 변수). 앱 서비스(`app-mysql` 또는 `app-postgresql`)가 `GET /products`에 `200`을 돌려줄 때까지 기다린다(최대 2분). 한 태스크 안의 모든 E2E 테스트 클래스가 한 번 띄운 스택을 공유하고, 끝나면 컨테이너와 볼륨을 지운다.
- HTTP는 JDK `HttpClient`로 보낸다. 상태 확인은 Lettuce(Redis)와 JDBC(그 스택의 DB)로 각 서비스에 직접 붙어 한다.
- DB 상태 확인 SQL은 두 DB에서 같은 문장을 쓴다. ID 비교처럼 표현이 다른 부분은 하네스가 DB별로 감싼다(MySQL `binary(16)` ↔ UUID 문자열).
- 마이그레이션 제약 확인(E4·E8)은 앱을 거치지 않고 JDBC로 그 스택의 DB에 직접 `INSERT`한다. 확인용 행은 테스트 안의 트랜잭션에서 쓰고 롤백해 남기지 않는다.
- 테스트끼리 데이터를 지우지 않는다. 대신 테스트마다 무작위 고객 ID(`e2e-<UUID>`)를 써서 서로 영향을 주지 않는다.
- 테스트 보고서의 표시 이름에 DB(`[mysql]`, `[postgresql]`)를 붙여 어느 스택에서 실패했는지 바로 알 수 있게 한다.
- 실패 시 앱 컨테이너 로그를 테스트 출력에 남긴다.

## 5. 시나리오

E2E는 `CART_TTL=10s`로 스택을 띄운다(4장 하네스가 환경 변수로 넘긴다). 운영·성능 측정에서는 기본값 `30m`이다. 아래 시나리오는 두 DB 스택에서 같은 기대 결과로 돈다.

| ID | 시나리오 | 확인 |
| --- | --- | --- |
| E1 | 장바구니 저장이 실제 Redis에 남는다 | `POST /cart`(`americano` 2, `cake` 1)가 `200`이고 `idempotencyKey`가 있다. Redis `cart:{customerId}`가 있고 TTL이 1–10초다. 값 JSON에 `idempotencyKey`·`lines`(`[{"productId":"americano","quantity":2},{"productId":"cake","quantity":1}]`)가 있고 `productName`·`price`가 없다 |
| E2 | 주문이 두 저장소에 걸쳐 이어진다 | E1과 같은 장바구니를 저장한 고객이 그 키로 `POST /orders` → `201`, `Location: /orders/{orderId}`. Redis `cart:{customerId}`가 없다. DB `orders`에 그 키의 행 1개(`id`가 `orderId`, `status` `CREATED`, `created_at`이 응답 `createdAt`과 마이크로초까지 같은 시각), `order_lines`에 2행. `Location`으로 `GET`하면 `200`이고 본문이 주문 응답과 같다(`lines` 2개 포함) |
| E3 | 장바구니가 TTL로 만료된다 | 장바구니 저장 후 Redis 키가 사라질 때까지 기다린다(최대 TTL + 5초, 0.5초 간격 확인). 사라진 뒤 `GET /cart`는 빈 장바구니(`idempotencyKey` `null`, `lines` `[]`, `totalAmount` 0, `expiresAt` `null`), 저장할 때 받은 키로 `POST /orders`는 `404 CART_NOT_FOUND` |
| E4 | 마이그레이션 제약이 DB에서 동작한다 | JDBC로 직접 쓸 때 다음은 실패한다: 이미 있는 `idempotency_key`로 `orders` 저장, `quantity` 0·100, `line_amount ≠ unit_price × quantity`, 없는 `order_id`를 가리키는 `order_lines`, 허용하지 않는 `status`(`UNKNOWN`, `created`). 대소문자만 다른 `idempotency_key`는 저장된다(MySQL `utf8mb4_bin` 확인) |
| E5 | 전액 승인 후 재호출 | 최초 201과 Location, 재호출과 조회는 200과 같은 결제 본문. PG와 DB 승인 각 1건의 거래 ID·금액·시각 일치. 주문 조회 및 같은 키 주문 재호출은 원래 주문 ID와 `PAID` |
| E6 | 거절 후 승인 | 거절 직후 주문은 `CREATED`, 시각 불변. 같은 키로 승인하면 새 ID가 생긴다. 승인 후 거절 토큰으로 재호출해도 200과 기존 승인. 두 시도의 개별 조회 결과와 DB·PG 기록 확인 |
| E7 | 소유권과 키 확인 | 타인 주문 결제와 승인·거절 조회는 404, 본인의 다른 주문 키는 409. 금액도 틀린 경우에 같은 우선순위를 적용하며 PG 기록과 DB 상태 불변 |
| E8 | 결제 제약 | 잘못된 FK·상태·수단·금액·결과 조합, 탭·줄바꿈만 있는 필수 문자열, 중복 거래 ID를 거절한다. 대소문자가 다른 거래 ID와 같은 주문의 여러 거절은 허용한다 |
| E9 | 결제 금액 대조 | 15,000원 주문에 미결제·거절 후·승인 후 각각 14,999원과 15,001원 요청 시 422. PG 기록·결제 건수·주문 상태·시각 불변. 정상 금액 재호출은 200과 기존 승인 |

결제 흐름에서는 앱 컨테이너의 `payment.fakepg` 로그에서 JSON을 추출해 주문 ID로 구분한다. 로그 수집 실패는 호출 0건으로 처리하지 않는다.

E1과 E2는 각자 다른 고객 ID를 쓴다. E2는 Redis 확인과 주문 요청 사이가 TTL(10초)보다 짧아야 하므로 장바구니 저장 직후 바로 주문한다. E2의 `created_at` 비교는 두 DB의 시각 저장 방식(MySQL `datetime(6)` UTC, PostgreSQL `timestamptz`)이 같은 순간을 돌려주는지도 함께 확인한다. E2의 재조회는 `lines`를 트랜잭션 안에서 읽는지(지연 로딩)를 확인한다. 단위 테스트는 저장소를 대체하므로 이 둘을 볼 수 없다.

기본 프로필에서는 `/actuator`, `/actuator/health`, `/actuator/prometheus` 요청이 모두 404인지 확인한다.

## 6. 수용 조건

1. Docker가 실행 중인 맥에서 이미지가 하나도 없는 상태로 `./gradlew e2eTest`를 실행하면 MySQL·PostgreSQL 두 스택 모두에서 E1–E9가 통과한다.
2. 실행이 끝나면(실패해도) E2E가 만든 컨테이너·네트워크·볼륨이 남지 않는다.
3. 로컬 개발 스택(`docker compose --profile ... up -d`)이 떠 있어도 `e2eTest`가 포트 충돌 없이 돈다.
4. Docker가 없어도 `./gradlew test`와 `./gradlew build`는 성공한다.
5. `compose.yaml`의 이미지 버전·자원 상한·고정 설정과 프로필 구성이 2장 표와 같다.
