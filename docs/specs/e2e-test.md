# E2E 테스트 명세

> 상태: 초안 · 작성일: 2026-10-16 · 최종 갱신일: 2026-10-16

> [ADR-0008](../adr/0008-postgresql-instead-of-sqlite.md)(PostgreSQL 전환)과 [ADR-0009](../adr/0009-test-environments.md)(테스트 환경 세 단계)를 바탕으로, 컨테이너로 띄운 앱에 실제 HTTP 요청을 보내 상품·장바구니·주문 흐름을 확인하는 E2E 테스트를 정의한다. 지금까지 사람이 `bootRun`·`curl`·`redis-cli`로 하던 수동 확인을 대체한다.

## 1. 범위

- 대상: [상품 조회](product-api.md), [장바구니](cart-api.md), [주문](order-api.md) API의 사용자 흐름과, 그 결과로 Redis·PostgreSQL에 남는 상태.
- 범위 밖: 성능·부하 측정(별도 스펙), 동시 요청 재현(동시성 단계), 장바구니 TTL 만료까지 기다리는 시나리오(30분), 기능별 세부 검증 규칙(이미 단위·통합 테스트가 확인한다).

E2E는 "실제 구성요소를 이어 붙였을 때 흐름이 맞는가"만 본다. 같은 규칙을 단위·통합 테스트와 중복해서 모두 다시 확인하지 않는다.

## 2. 실행 환경

저장소 루트에 Compose 파일 두 개를 둔다.

- `compose.yaml`: 서비스·자원·설정 정의. E2E와 이후 성능 측정이 이 파일 하나를 쓴다. 호스트 포트를 열지 않는다.
- `compose.override.yaml`: 로컬 개발용으로 호스트 포트(`8080`, `5432`, `6379`)만 연다. `docker compose` 명령을 `-f` 없이 실행하면 자동으로 합쳐진다. E2E는 `compose.yaml`만 지정해 띄우므로 로컬 개발 스택과 포트가 겹치지 않는다.

| 서비스 | 이미지 | 자원 상한 | 고정 설정 |
| --- | --- | --- | --- |
| `app` | 저장소 `Dockerfile`로 빌드(`bootJar` 결과 복사, 베이스는 Eclipse Temurin 21 JRE의 정확한 패치 버전 태그) | `cpus: 2`, `mem_limit: 1g` | JVM `-Xms512m -Xmx512m -XX:+UseG1GC`, Hikari `maximum-pool-size=10` |
| `postgres` | `postgres:18.6` | `cpus: 2`, `mem_limit: 1g` | `max_connections=100`, `shared_buffers=256MB`, DB·사용자 `payment_playground`/`payment` |
| `redis` | `redis:7.4`(정확한 패치 버전 태그) | `cpus: 1`, `mem_limit: 256m` | 영속화 끔(`--save "" --appendonly no`) |

- `app`은 `postgres`·`redis`의 헬스체크(`pg_isready`, `redis-cli ping`)가 통과한 뒤 뜬다.
- 앱의 DB·Redis 접속 정보는 환경 변수로 넘긴다([ADR-0008](../adr/0008-postgresql-instead-of-sqlite.md)).
- 정확한 패치 버전 태그는 구현 계획에서 확인해 고정한다. 바꿀 때는 이 표를 함께 고친다.

## 3. Gradle 구성

- 소스셋 `src/e2eTest/kotlin`, 패키지 `io.github.dudco.paymentplayground.e2e`. E2E 테스트는 특정 클래스가 아니라 HTTP·Redis·DB만 상대하므로 [코드 컨벤션](../conventions.md) 5장의 "대상 클래스와 같은 패키지" 대신 이 패키지 하나에 둔다. 앱의 `src/main` 타입을 import하지 않는다. 테스트 의존성(JUnit, Jackson, JDBC 드라이버, Lettuce)은 기존 테스트 클래스패스를 이어받고, `org.testcontainers:testcontainers`만 추가한다.
- 태스크 `e2eTest`: `bootJar`에 의존하고 JUnit 플랫폼으로 실행한다. `check`·`build`·`test`에는 연결하지 않는다.
- 실행: `./gradlew e2eTest`. Docker가 실행 중이어야 한다.

## 4. 테스트 하네스

- 테스트 시작 시 Testcontainers `ComposeContainer`가 `compose.yaml`로 세 서비스를 띄운다. 앱은 `GET /products`가 `200`을 돌려줄 때까지 기다린다(최대 2분). 모든 E2E 테스트 클래스가 한 번 띄운 스택을 공유하고, 끝나면 컨테이너와 볼륨을 지운다.
- HTTP는 JDK `HttpClient`로 보낸다. 상태 확인은 Lettuce(Redis)와 JDBC(PostgreSQL)로 각 서비스에 직접 붙어 한다.
- 테스트끼리 데이터를 지우지 않는다. 대신 테스트마다 무작위 고객 ID(`e2e-<UUID>`)를 써서 서로 영향을 주지 않는다.
- 실패 시 앱 컨테이너 로그를 테스트 출력에 남긴다.

## 5. 시나리오

| ID | 시나리오 | 확인 |
| --- | --- | --- |
| E1 | 상품 목록 | `GET /products`가 `200`, 5개, 첫 상품 `americano`/4500 |
| E2 | 장바구니 저장 | `POST /cart`(`americano` 2, `cake` 1)가 `200`, `totalAmount` 15000, `idempotencyKey` 있음. Redis `cart:{customerId}`가 있고 TTL이 1–1800초, 값 JSON에 `idempotencyKey`·`lines`가 있고 `productName`·`price`가 없음 |
| E3 | 장바구니 조회는 TTL을 늘리지 않음 | E2 직후 TTL을 읽고 `GET /cart` 뒤 다시 읽으면 늘지 않음. 응답의 `idempotencyKey`가 E2와 같음 |
| E4 | 주문 생성 | E2의 키로 `POST /orders`가 `201`, `Location: /orders/{orderId}`, `status` `CREATED`, `totalAmount` 15000, 라인 `americano`·`cake` 순서. Redis `cart:{customerId}`가 없음. `orders`에 그 키의 행 1개(`status` `CREATED`, `created_at`이 응답 `createdAt`과 같은 시각), `order_lines`에 2행 |
| E5 | 같은 키 재요청 | 같은 요청이 `200`, 본문이 E4 응답과 같음. `orders` 행은 여전히 1개 |
| E6 | 주문 조회 | `GET /orders/{orderId}`가 `200`, 본문이 E4 응답과 같음. 다른 고객 ID로는 `404 ORDER_NOT_FOUND`, `GET /orders/not-a-uuid`도 `404 ORDER_NOT_FOUND` |
| E7 | 장바구니 없이 주문 | 새 고객이 임의 키로 `POST /orders` → `404 CART_NOT_FOUND`, 그 키의 주문 없음 |
| E8 | 장바구니와 다른 키 | 장바구니를 저장한 고객이 다른 키로 `POST /orders` → `409 IDEMPOTENCY_KEY_MISMATCH`, 응답 본문에 보낸 키 값이 없음, 주문 없음, Redis 장바구니 그대로 |
| E9 | 헤더 누락·공백 | `Idempotency-Key` 없음, 공백, `X-Customer-ID` 없음 → 모두 `400 VALIDATION_ERROR` |
| E10 | 빈 DB에 마이그레이션 적용 | `flyway_schema_history`에 버전 `1`이 성공으로 기록됨 |

E2–E6은 한 고객의 이어지는 흐름이므로 한 테스트 메서드 안에서 차례로 확인한다.

## 6. 수용 조건

1. Docker가 실행 중인 맥에서 이미지가 하나도 없는 상태로 `./gradlew e2eTest`를 실행하면 E1–E10이 모두 통과한다.
2. 실행이 끝나면(실패해도) E2E가 만든 컨테이너·네트워크·볼륨이 남지 않는다.
3. 로컬 개발 스택(`docker compose up -d`)이 떠 있어도 `e2eTest`가 포트 충돌 없이 돈다.
4. Docker가 없어도 `./gradlew test`와 `./gradlew build`는 성공한다.
5. `compose.yaml`의 이미지 버전·자원 상한·고정 설정이 2장 표와 같다.
