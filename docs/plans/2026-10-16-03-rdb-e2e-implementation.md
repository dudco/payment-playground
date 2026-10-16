# MySQL·PostgreSQL 전환과 E2E 테스트 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 주문 RDB를 SQLite에서 MySQL 8.4·PostgreSQL 18.6 두 DB로 바꾸고, 단위 테스트에서 DB를 빼며, 두 DB 스택에서 도는 E2E 테스트(E1–E4)를 추가한다.

**Architecture:** 앱은 접속 URL만 보고 DB를 정하고 Flyway는 `db/migration/{vendor}` 폴더를 적용한다. 단위 테스트는 주문 저장소·트랜잭션 관리자를 테스트 대역으로 바꾸고 컨트롤러는 `@WebMvcTest`로 서비스를 대체한다. E2E는 별도 소스셋에서 Testcontainers `ComposeContainer`로 `compose.yaml`을 DB 프로필별로 띄우고 HTTP·Redis·JDBC로 확인한다.

**Tech Stack:** Kotlin 2.3.21, Spring Boot 4.1.1(WebMVC, Data JPA, Data Redis, Flyway), Hibernate 7, MySQL Connector/J, PostgreSQL JDBC, Testcontainers 2.0.5(Spring Boot BOM), Lettuce, JDK `HttpClient`, Docker Compose, JUnit 5, Mockito

**Spec:** [E2E 테스트 명세](../specs/e2e-test.md), [ADR-0008](../adr/0008-mysql-and-postgresql-instead-of-sqlite.md), [ADR-0009](../adr/0009-test-environments.md). 동작 기준은 [주문 API 명세](../specs/order-api.md) 3장·8장과 [데이터 모델](../data-model.md) 5장.

## Global Constraints

- HTTP 계약(경로, 헤더, JSON 필드·값, 상태 코드, 오류 코드)과 Redis 키·값 형식은 바꾸지 않는다. 주문 응답의 `orderId`는 UUID 문자열이다.
- 버전: MySQL `mysql:8.4.11`, PostgreSQL `postgres:18.6`, Redis `redis:7.4.11`, 앱 베이스 `eclipse-temurin:21.0.12.1_1-jre`(2026-10-16 Docker Hub 확인). 바꿀 때는 [E2E 명세](../specs/e2e-test.md) 2장 표를 함께 고친다.
- 라이브러리 버전은 Spring Boot BOM을 따른다. 버전을 직접 적지 않는다.
- 앱 코드에 DB 종류 분기를 두지 않는다. 격리 수준을 설정하지 않는다(각 DB 기본값).
- 두 DB의 마이그레이션은 같은 버전 번호와 같은 의미를 가진다. 제약 이름·순서까지 맞출 필요는 없다.
- `./gradlew test`는 DB·Redis·Docker 없이 통과해야 한다. `@SpringBootTest`를 두지 않는다.
- E2E 코드는 `src/main` 타입을 import하지 않는다.
- Docker가 필요한 태스크(`e2eTest*`)는 `check`·`build`·`test`에 연결하지 않는다.
- 기존 Kotlin 소스는 탭으로 들여쓴다. 주석(KDoc)은 한국어로 쓴다. 파일 이동·삭제는 `git mv`/`git rm`.

## Review Focus

명세가 직접 말하지 않지만 사용자가 만날 가능성이 높은 깨짐과 기대 동작이다.

1. MySQL에서 `@Enumerated(EnumType.STRING)` 열은 Hibernate가 `enum(...)` 타입을 기대해 `varchar` 열과 스키마 검증이 어긋난다 → 앱이 MySQL에서도 뜬다. `status`에 `@JdbcTypeCode(SqlTypes.VARCHAR)`를 붙인다 (Task 1, E2E 부팅으로 확인).
2. 나노초가 있는 시각으로 주문 → `POST` 응답의 `createdAt`과 이후 `GET`·DB 값이 같다 (Task 1 `OrderTest`, Task 5 E2).
3. `GET /orders/{orderId}`에 UUID가 아닌 값 → `400`이나 `500`이 아니라 `404 ORDER_NOT_FOUND`다. 엔티티 ID가 `UUID`가 되면서 파싱 실패가 새로 생긴다 (Task 1 `OrderServiceTest`).
4. MySQL 기본 정렬은 대소문자를 구분하지 않는다 → 대소문자만 다른 멱등키는 다른 키로 저장된다 (Task 2 마이그레이션, Task 5 E4).
5. 고객 ID가 255자를 넘으면 MySQL `varchar(255)`에 들어가지 않아 PostgreSQL과 결과가 갈린다 → 이번 범위에서는 막지 않고 주문 스펙 7장 알려진 한계에 적는다 (Task 2 Step 5).

## 테스트 실행

- 단위: `./gradlew test`, 한 클래스는 `./gradlew test --tests '<FQCN>'`. 원격 작업 환경에서도 돈다.
- E2E: `./gradlew e2eTest`(두 DB), `./gradlew e2eTestMysql`, `./gradlew e2eTestPostgresql`. Docker가 실행 중인 맥에서만 돈다. **Task 3–5의 Docker 확인 단계는 사용자가 맥에서 실행하고 결과를 알려준다.** 실행자는 그 전까지 컴파일(`./gradlew compileE2eTestKotlin`)과 단위 테스트까지만 확인한다.

---

### Task 1: 주문 엔티티를 UUID·마이크로초로 바꾸고 주문 테스트를 DB 없는 단위 테스트로 전환

**Files:**
- Modify: `src/main/kotlin/io/github/dudco/paymentplayground/order/domain/Order.kt`
- Modify: `src/main/kotlin/io/github/dudco/paymentplayground/order/repository/OrderRepository.kt`
- Modify: `src/main/kotlin/io/github/dudco/paymentplayground/order/service/OrderService.kt`
- Delete: `src/main/kotlin/io/github/dudco/paymentplayground/support/InstantTextConverter.kt`
- Create: `src/test/kotlin/io/github/dudco/paymentplayground/order/repository/InMemoryOrderRepository.kt`
- Create: `src/test/kotlin/io/github/dudco/paymentplayground/support/NoOpTransactionManager.kt`
- Modify: `src/test/kotlin/io/github/dudco/paymentplayground/order/OrderTestFixtures.kt`
- Modify: `src/test/kotlin/io/github/dudco/paymentplayground/order/domain/OrderTest.kt`
- Modify: `src/test/kotlin/io/github/dudco/paymentplayground/order/service/OrderServiceTest.kt`
- Modify: `src/test/kotlin/io/github/dudco/paymentplayground/order/controller/OrderControllerTest.kt`
- Delete: `src/test/kotlin/io/github/dudco/paymentplayground/order/repository/OrderPersistenceTest.kt`, `.../PaymentPlaygroundApplicationTests.kt`, `.../support/DatabaseCleaner.kt`, `.../support/InstantTextConverterTest.kt`

**Interfaces:**
- Produces: `Order.id: UUID?`, `OrderLine.id: UUID?`, `OrderRepository : JpaRepository<Order, UUID>`(`findByIdempotencyKey(String): Order?` 유지). `OrderResult.orderId`는 `id.toString()`. `OrderService.get(customerId: String, orderId: String)` 시그니처 유지.
- Produces(테스트): `class InMemoryOrderRepository : OrderRepository` — `val saved: List<Order>`, `fun clear()`. `class NoOpTransactionManager : PlatformTransactionManager`.

삭제하는 테스트가 확인하던 것 중 실제 DB가 필요한 것(저장 후 재조회, 라인 정렬, DB 제약, Flyway 적용, 컨텍스트 기동)은 Task 5의 E2·E4와 E2E 부팅이 대신한다.

- [x] **Step 1: `OrderTest`에 시각 절삭 테스트를 추가한다**

```kotlin
@Test
fun `생성 시각과 변경 시각은 마이크로초로 자른다`() {
	val order = Order("key-1", "customer-001", listOf(OrderLine("americano", "아메리카노", 4500, 1)),
		Instant.parse("2026-10-14T03:10:00.123456789Z"))

	assertEquals(Instant.parse("2026-10-14T03:10:00.123456Z"), order.createdAt)
	assertEquals(order.createdAt, order.updatedAt)
}
```

- [x] **Step 2: 실패를 확인한다**

Run: `./gradlew test --tests 'io.github.dudco.paymentplayground.order.domain.OrderTest'`
Expected: 새 테스트 FAIL(`...123456789Z`가 그대로 나옴)

- [x] **Step 3: 엔티티를 바꾼다**
  - `Order.id`, `OrderLine.id`: `UUID?`, `@GeneratedValue(strategy = GenerationType.UUID)` 유지.
  - 모든 `columnDefinition`과 `@Convert(InstantTextConverter)`를 지운다. `@JoinColumn`은 `name`, `nullable`, `updatable`만 남긴다.
  - `status`에 `@JdbcTypeCode(SqlTypes.VARCHAR)`를 추가한다(Review Focus 1).
  - `createdAt`·`updatedAt` 초기값은 `now.truncatedTo(ChronoUnit.MICROS)`.
  - `InstantTextConverter.kt`와 그 테스트를 지운다.

- [x] **Step 4: Step 1 테스트가 통과하는지 확인한다**

Run: `./gradlew test --tests 'io.github.dudco.paymentplayground.order.domain.OrderTest'`
Expected: PASS

- [x] **Step 5: 테스트 대역을 만든다**
  - `NoOpTransactionManager`: `getTransaction`은 `SimpleTransactionStatus()`를 돌려주고 `commit`·`rollback`은 아무것도 하지 않는다.
  - `InMemoryOrderRepository : OrderRepository by Mockito.mock(OrderRepository::class.java)`로 쓰지 않는 메서드는 목에 맡기고 `save`, `findById(UUID)`, `findByIdempotencyKey`만 메모리 리스트로 구현한다. `save`는 ID가 없으면 `ReflectionTestUtils.setField(order, "id", UUID.randomUUID())`로 채운다. `@Component`를 붙이지 않는다.
  - `OrderTestFixtures.kt`: `OrderTestConfiguration`을 지우고 `ORDER_TEST_NOW`, `saveDefaultCart`는 남긴다.

- [x] **Step 6: `OrderServiceTest`를 단위 테스트로 바꾼다**

`@SpringBootTest`와 `DatabaseCleaner`를 지우고 `@BeforeEach`에서 직접 조립한다:
`OrderService(orders, carts, CartService(carts, catalog, SequentialIdempotencyKeyGenerator(), clock), catalog, TransactionTemplate(NoOpTransactionManager()), clock)`.
기존 테스트 이름과 단언은 유지하고 `orderRepository.count()`만 `orders.saved.size`로 바꾼다. 마지막 테스트(`없는 주문, 다른 고객의 주문, UUID가 아닌 ID는 ORDER_NOT_FOUND다`)는 그대로 두면 `"not-a-uuid"`에서 실패한다.

- [x] **Step 7: 실패를 확인한다**

Run: `./gradlew test --tests 'io.github.dudco.paymentplayground.order.service.OrderServiceTest'`
Expected: 컴파일 오류(`OrderRepository` ID 타입) 또는 `UUID가 아닌 ID` 테스트 FAIL(`IllegalArgumentException`)

- [x] **Step 8: 저장소와 서비스를 바꾼다**
  - `OrderRepository : JpaRepository<Order, UUID>`.
  - `OrderService.get`: `orderId`를 `UUID`로 파싱하고, 실패하면 `orderNotFound()`를 던진다. 나머지 동작은 그대로다.
  - `toResult()`의 `orderId = checkNotNull(id).toString()`. `place`의 `!!`는 `checkNotNull`로 바꿔 경고를 없앤다.

- [x] **Step 9: `OrderControllerTest`를 `@WebMvcTest`로 바꾼다**

`@WebMvcTest(controllers = [OrderController::class])`, `@Import(CustomerWebConfig::class, HeaderCurrentCustomerResolver::class)`, `@MockitoBean lateinit var orderService: OrderService`. 각 테스트는 서비스가 돌려줄 `PlaceOrderResult`/`OrderResult`를 스텁하거나(`cartNotFound()`, `idempotencyKeyMismatch()`, `orderNotFound()`를 던지게 하거나) 한다. 기존 HTTP 단언(상태 코드, JSON 경로와 값, `Location`, 오류 코드, 409 메시지에 키가 없음)은 유지한다. 추가·변경 단언:
  - `멱등키 앞뒤 공백은 제거한다`: `verify(orderService).place("customer-001", "key-1")`.
  - `헤더가 없거나 비면 400 VALIDATION_ERROR다`: `verifyNoInteractions(orderService)`.
  - 스텁의 `orderId`는 고정 UUID 문자열 `"0b8f6a3e-5d2c-4a7b-9e1f-2c3d4e5f6a7b"`, `createdAt`은 `ORDER_TEST_NOW`.

- [x] **Step 10: DB를 쓰는 테스트와 설정을 지운다**

`OrderPersistenceTest`, `PaymentPlaygroundApplicationTests`, `DatabaseCleaner`를 `git rm`한다. 아직 SQLite 설정(`src/test/resources/application.properties`, Gradle의 `test-db`)은 Task 2에서 정리한다.

- [x] **Step 11: 전체 단위 테스트를 돌린다**

Run: `./gradlew test`
Expected: BUILD SUCCESSFUL. `grep -rl SpringBootTest src/test`가 아무것도 출력하지 않는다.

- [x] **Step 12: 커밋한다**

```bash
git add -A src
git commit -m "refactor: 주문 ID를 UUID로, 시각을 마이크로초로 바꾸고 주문 테스트를 DB 없는 단위 테스트로 전환"
```

---

### Task 2: SQLite를 MySQL·PostgreSQL로 바꾼다 (의존성, 설정, 마이그레이션)

**Files:**
- Modify: `build.gradle.kts`
- Modify: `src/main/resources/application.properties`
- Modify: `src/test/resources/application.properties`
- Delete: `src/main/resources/db/migration/V1__create_orders.sql`
- Create: `src/main/resources/db/migration/mysql/V1__create_orders.sql`
- Create: `src/main/resources/db/migration/postgresql/V1__create_orders.sql`
- Modify: `.gitignore`, `docs/specs/order-api.md`(7장)
- Delete: `data/` 디렉터리

**Interfaces:**
- Consumes: Task 1의 엔티티 매핑(`UUID`, `Instant`, `status` VARCHAR).
- Produces: 환경 변수 `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `REDIS_HOST`, `REDIS_PORT`, `PAYMENT_PLAYGROUND_CART_TTL`(Spring 완화 바인딩으로 `payment-playground.cart.ttl`), `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`. 마이그레이션 폴더 `db/migration/mysql`, `db/migration/postgresql`.

- [ ] **Step 1: 의존성을 바꾼다**

제거: `org.hibernate.orm:hibernate-community-dialects`, `org.xerial:sqlite-jdbc`. 추가: `implementation("org.flywaydb:flyway-mysql")`, `implementation("org.flywaydb:flyway-database-postgresql")`, `runtimeOnly("com.mysql:mysql-connector-j")`, `runtimeOnly("org.postgresql:postgresql")`. `tasks.withType<Test>`의 `test-db` `doFirst` 블록과 주석을 지운다(`useJUnitPlatform()`은 남긴다).

- [ ] **Step 2: 앱 설정을 바꾼다** (`src/main/resources/application.properties`)

```properties
spring.datasource.url=jdbc:mysql://localhost:3306/payment_playground?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true
spring.datasource.username=payment
spring.datasource.password=payment
spring.jpa.hibernate.ddl-auto=validate
spring.jpa.open-in-view=false
spring.jpa.properties.hibernate.jdbc.time_zone=UTC
spring.flyway.locations=classpath:db/migration/{vendor}
```
`spring.datasource.driver-class-name`과 `spring.jpa.database-platform`은 지운다(URL로 자동 결정). Redis·장바구니 TTL 설정은 그대로 둔다. 기본값은 로컬 Compose MySQL이다([ADR-0008](../adr/0008-mysql-and-postgresql-instead-of-sqlite.md)).

테스트 설정(`src/test/resources/application.properties`)은 datasource·JPA·Flyway 줄과 SQLite 주석을 지우고 앱 이름, Redis, 장바구니 TTL만 남긴다.

- [ ] **Step 3: 마이그레이션을 쓴다**

공통 의미는 [주문 스펙](../specs/order-api.md) 3장 표 그대로다(`CHECK`·`UNIQUE`·FK 포함). `UNIQUE (order_id, product_id)`가 `order_id`로 시작하므로 별도 인덱스는 두지 않는다.

| 열 | MySQL | PostgreSQL |
| --- | --- | --- |
| `id`, `order_lines.order_id` | `binary(16)` | `uuid` |
| `idempotency_key` | `varchar(255) COLLATE utf8mb4_bin` | `text` |
| `customer_id`, `product_id`, `product_name` | `varchar(255)` | `text` |
| `status` | `varchar(20)` | `text` |
| `total_amount`, `unit_price`, `line_amount` | `bigint` | `bigint` |
| `quantity` | `int` | `integer` |
| `created_at`, `updated_at` | `datetime(6)` | `timestamptz` |

MySQL 테이블은 `ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci`로 끝낸다. MySQL 파일은 두 `CREATE TABLE`만 담는다(DDL 비트랜잭션, ADR-0008). 기존 `db/migration/V1__create_orders.sql`은 `git rm`한다.

- [ ] **Step 4: SQLite 흔적을 지운다**

`data/` 디렉터리를 지우고 `.gitignore`의 `# Local SQLite database` 블록을 지운다. `dump.rdb`를 `.gitignore`에 추가한다(로컬 Redis 덤프).

- [ ] **Step 5: 주문 스펙 7장에 알려진 한계를 추가한다** (Review Focus 5)

> - **긴 고객 ID.** MySQL에서는 255자를 넘는 고객 ID나 멱등키로 주문하면 열 길이 초과로 `500`이 된다. PostgreSQL은 길이 제한이 없다. 헤더 길이 검증은 이후 단계에서 정한다.

- [ ] **Step 6: 빌드와 단위 테스트를 확인한다**

Run: `./gradlew test bootJar && grep -rni "sqlite" src build.gradle.kts`
Expected: BUILD SUCCESSFUL, `grep` 출력 없음. (실제 두 DB에서의 마이그레이션·스키마 검증은 Task 3 Step 5에서 확인한다.)

- [ ] **Step 7: 커밋한다**

```bash
git add -A build.gradle.kts src .gitignore data docs/specs/order-api.md
git commit -m "feat: 주문 RDB를 SQLite에서 MySQL·PostgreSQL로 전환하고 DB별 마이그레이션 추가"
```

---

### Task 3: 앱 이미지와 Compose 스택

**Files:**
- Create: `Dockerfile`, `.dockerignore`, `compose.yaml`, `compose.override.yaml`
- Modify: `build.gradle.kts`(`bootJar` 파일 이름)
- Modify: `README.md`(기술 스택, 실행)

**Interfaces:**
- Consumes: Task 2의 환경 변수 이름.
- Produces: Compose 서비스 `app-mysql`, `app-postgresql`(포트 8080), `mysql`(3306), `postgres`(5432), `redis`(6379). 프로필 `mysql`, `postgresql`. 환경 변수 `CART_TTL`(기본 `30m`). DB 이름·사용자·비밀번호 `payment_playground`/`payment`/`payment`, MySQL root 비밀번호 `root`.

- [ ] **Step 1: 이미지 정의를 쓴다**
  - `build.gradle.kts`: `tasks.bootJar { archiveFileName = "app.jar" }`.
  - `Dockerfile`: `FROM eclipse-temurin:21.0.12.1_1-jre`, `build/libs/app.jar`를 `/app/app.jar`로 복사, `ENTRYPOINT ["java", "-Xms512m", "-Xmx512m", "-XX:+UseG1GC", "-jar", "/app/app.jar"]`. 이미지 안에서 빌드하지 않는다.
  - `.dockerignore`: `build/libs/app.jar`만 컨텍스트에 들어가게 한다(`*` 후 `!build/libs/app.jar`).

- [ ] **Step 2: `compose.yaml`을 쓴다**

[E2E 명세](../specs/e2e-test.md) 2장 표의 값을 그대로 쓴다. 정할 것:
  - `x-app` 앵커: `build: .`, `cpus: 2`, `mem_limit: 1g`, 환경 변수 `REDIS_HOST: redis`, `PAYMENT_PLAYGROUND_CART_TTL: ${CART_TTL:-30m}`, `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: 10`, `SPRING_DATASOURCE_USERNAME/PASSWORD: payment`.
  - `app-mysql`(프로필 `mysql`): `SPRING_DATASOURCE_URL: jdbc:mysql://mysql:3306/payment_playground?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`, `depends_on` `mysql`·`redis` `condition: service_healthy`.
  - `app-postgresql`(프로필 `postgresql`): `SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/payment_playground`, `depends_on` `postgres`·`redis`.
  - `mysql`(프로필 `mysql`): `command: ["--max-connections=100", "--innodb-buffer-pool-size=256M"]`, 헬스체크 `mysqladmin ping -h 127.0.0.1 -uroot -proot`.
  - `postgres`(프로필 `postgresql`): `command: ["postgres", "-c", "max_connections=100", "-c", "shared_buffers=256MB"]`, 헬스체크 `pg_isready -U payment -d payment_playground`.
  - `redis`(프로필 없음): `command: ["redis-server", "--save", "", "--appendonly", "no"]`, 헬스체크 `redis-cli ping`.
  - 호스트 포트(`ports`)를 열지 않는다.

- [ ] **Step 3: `compose.override.yaml`을 쓴다**

`ports`만 연다: `app-mysql`·`app-postgresql` `8080:8080`, `mysql` `3306:3306`, `postgres` `5432:5432`, `redis` `6379:6379`.

- [ ] **Step 4: README를 고친다**

기술 스택의 SQLite 두 줄을 "MySQL 8.4 / PostgreSQL 18: 주문·결제 데이터(둘 다 지원, [ADR-0008](docs/adr/0008-mysql-and-postgresql-instead-of-sqlite.md))", "Flyway: DB별 마이그레이션(`src/main/resources/db/migration/{mysql,postgresql}`)"으로 바꾼다. 실행 절에 다음을 적는다: `./gradlew test`(DB·Redis 불필요), 로컬 개발 `docker compose --profile mysql up -d mysql redis` 후 `./gradlew bootRun`, 앱까지 컨테이너로 `./gradlew bootJar && docker compose --profile postgresql up -d --build`.

- [ ] **Step 5: 맥에서 두 스택을 띄워 확인한다 (사용자)**

```bash
./gradlew bootJar
for p in mysql postgresql; do
  docker compose --profile $p up -d --build --wait
  curl -s -X POST localhost:8080/cart -H 'X-Customer-ID: c1' -H 'Content-Type: application/json' \
    -d '{"lines":[{"productId":"americano","quantity":1}]}' | tee /tmp/cart.json
  KEY=$(jq -r .idempotencyKey /tmp/cart.json)
  curl -s -i -X POST localhost:8080/orders -H 'X-Customer-ID: c1' -H "Idempotency-Key: $KEY"
  docker compose --profile $p down -v
done
```
Expected: 두 프로필 모두 앱이 healthy로 뜨고(=Flyway·스키마 검증 통과) 주문 요청이 `201`. 실패하면 `docker compose --profile $p logs app-$p`를 첨부한다.

- [ ] **Step 6: 커밋한다**

```bash
git add Dockerfile .dockerignore compose.yaml compose.override.yaml build.gradle.kts README.md
git commit -m "build: 앱 Dockerfile과 MySQL·PostgreSQL 프로필 Compose 스택 추가"
```

---

### Task 4: E2E 소스셋·태스크·하네스와 E1

**Files:**
- Modify: `build.gradle.kts`
- Create (모두 `src/e2eTest/kotlin/io/github/dudco/paymentplayground/e2e/`): `E2eDb.kt`, `E2eStack.kt`, `E2eHttp.kt`, `AppLogsOnFailure.kt`, `E2eDisplayNameGenerator.kt`, `CartRedisE2eTest.kt`

**Interfaces:**
- Consumes: Task 3의 서비스 이름·포트·프로필·`CART_TTL`·DB 계정.
- Produces:
  - `enum class E2eDb(val profile: String, val appService: String, val dbService: String, val dbPort: Int)` — `MYSQL("mysql", "app-mysql", "mysql", 3306)`, `POSTGRESQL("postgresql", "app-postgresql", "postgres", 5432)`. `companion fun current(): E2eDb`(시스템 속성 `e2e.db`). SQL 조각: `fun uuidParam(): String`(MySQL `UUID_TO_BIN(?)`, PostgreSQL `CAST(? AS uuid)`), `fun newUuid(): String`(`UUID_TO_BIN(UUID())` / `gen_random_uuid()`), `fun now(): String`(`CURRENT_TIMESTAMP(6)` / `now()`), `fun readInstant(rs: ResultSet, column: String): Instant`(MySQL `LocalDateTime` UTC, PostgreSQL `OffsetDateTime`), `fun jdbcUrl(host: String, port: Int): String`.
  - `object E2eStack` — 처음 접근할 때 스택을 띄운다. `val db: E2eDb`, `val baseUrl: String`, `fun redis(): RedisCommands<String, String>`, `fun <T> jdbc(block: (Connection) -> T): T`, `fun appLogs(): String`.
  - `object E2eHttp` — `fun get(path: String, customerId: String): HttpResponse<String>`, `fun post(path: String, customerId: String, body: String?, headers: Map<String, String> = emptyMap()): HttpResponse<String>`, `fun json(text: String): JsonNode`(Jackson 3).
  - `fun newCustomerId(): String` = `"e2e-${UUID.randomUUID()}"`.

- [ ] **Step 1: Gradle 구성을 추가한다**
  - `sourceSets.create("e2eTest")`. 설정 `e2eTestImplementation`·`e2eTestRuntimeOnly`가 `testImplementation`·`testRuntimeOnly`를 상속한다. `src/main` 출력은 클래스패스에 넣지 않는다.
  - 의존성: `e2eTestImplementation("org.testcontainers:testcontainers")`, `("io.lettuce:lettuce-core")`, `("tools.jackson.module:jackson-module-kotlin")`, `e2eTestRuntimeOnly("com.mysql:mysql-connector-j")`, `("org.postgresql:postgresql")`.
  - `e2eTestMysql`, `e2eTestPostgresql`: `Test` 타입. `testClassesDirs`·`classpath`를 `e2eTest` 소스셋으로, `systemProperty("e2e.db", ...)`, `systemProperty("e2e.projectDir", rootDir.absolutePath)`, `systemProperty("junit.jupiter.displayname.generator.default", "io.github.dudco.paymentplayground.e2e.E2eDisplayNameGenerator")`, `dependsOn(tasks.bootJar)`, `ignoreFailures = true`, 실패 수를 `afterSuite`(루트 스위트)에서 공유 카운터에 더한다. `e2eTestPostgresql`은 `mustRunAfter(e2eTestMysql)`.
  - `e2eTest`: `group = "verification"`, 두 태스크에 의존, `doLast`에서 카운터가 0보다 크면 `GradleException("E2E 실패 N건")`. 이렇게 해서 한쪽이 실패해도 다른 쪽이 돌고, 결과는 실패로 끝난다.

- [ ] **Step 2: 하네스를 쓴다**
  - `E2eStack`: Testcontainers 2.x `ComposeContainer`에 `File(projectDir, "compose.yaml")` 하나만 지정(`compose.override.yaml`을 합치지 않음), 로컬 `docker compose` 사용, 이미지 빌드 허용, 환경 변수 `COMPOSE_PROFILES=<db.profile>`, `CART_TTL=10s`. `withExposedService(db.appService, 8080, Wait.forHttp("/products").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)))`, `db.dbService`/`db.dbPort`, `redis`/6379. 볼륨까지 지우도록 설정하고, JVM 종료 훅에서 `stop()`한다. JDBC는 `db.jdbcUrl(host, port)`에 `payment`/`payment`, Redis는 Lettuce `RedisClient`.
  - `AppLogsOnFailure`: JUnit `TestWatcher`. `testFailed`에서 `E2eStack.appLogs()`(앱 서비스 컨테이너 로그)를 표준 오류로 출력한다.
  - `E2eDisplayNameGenerator`: `DisplayNameGenerator.Standard`를 상속해 클래스·메서드 표시 이름 앞에 `[mysql] `/`[postgresql] `을 붙인다.
  - 모든 E2E 테스트 클래스에 `@ExtendWith(AppLogsOnFailure::class)`.

- [ ] **Step 3: E1을 쓴다** (`CartRedisE2eTest`)

```kotlin
@Test
fun `E1 장바구니 저장이 실제 Redis에 남는다`() {
	val customerId = newCustomerId()
	val res = E2eHttp.post("/cart", customerId, """{"lines":[{"productId":"americano","quantity":2},{"productId":"cake","quantity":1}]}""")

	assertEquals(200, res.statusCode())
	assertNotNull(E2eHttp.json(res.body())["idempotencyKey"].stringValue())
	val key = "cart:$customerId"
	assertTrue(E2eStack.redis().ttl(key) in 1..10)
	val stored = E2eHttp.json(E2eStack.redis().get(key))
	assertEquals(E2eHttp.json(res.body())["idempotencyKey"], stored["idempotencyKey"])
	assertEquals(E2eHttp.json("""[{"productId":"americano","quantity":2},{"productId":"cake","quantity":1}]"""), stored["lines"])
	assertFalse(stored.toString().contains("productName"))
	assertFalse(stored.toString().contains("price"))
}
```

- [ ] **Step 4: 컴파일을 확인한다**

Run: `./gradlew compileE2eTestKotlin test`
Expected: BUILD SUCCESSFUL. `./gradlew check --dry-run`에 `e2eTest`가 나오지 않는다.

- [ ] **Step 5: 맥에서 E1을 돌린다 (사용자)**

Run: `./gradlew e2eTest`
Expected: `[mysql]`·`[postgresql]` 각각 E1 PASS. 끝난 뒤 `docker ps -a`·`docker volume ls`에 E2E가 만든 것이 없다. 로컬 개발 스택(`docker compose --profile mysql up -d`)을 띄운 채로 다시 돌려도 통과한다(포트 충돌 없음).

- [ ] **Step 6: 커밋한다**

```bash
git add build.gradle.kts src/e2eTest
git commit -m "test: E2E 소스셋·태스크·Compose 하네스와 장바구니 Redis 저장 시나리오(E1) 추가"
```

---

### Task 5: E2–E4 시나리오

**Files:**
- Modify: `src/e2eTest/kotlin/io/github/dudco/paymentplayground/e2e/CartRedisE2eTest.kt`(E3)
- Create: `src/e2eTest/kotlin/io/github/dudco/paymentplayground/e2e/OrderFlowE2eTest.kt`(E2)
- Create: `src/e2eTest/kotlin/io/github/dudco/paymentplayground/e2e/MigrationConstraintsE2eTest.kt`(E4)
- Modify: `README.md`(E2E 실행), `docs/specs/e2e-test.md`·`docs/adr/0008…`·`docs/adr/0009…`의 상태는 바꾸지 않는다(사용자 승인 후 별도)

**Interfaces:**
- Consumes: Task 4의 `E2eStack`, `E2eDb`, `E2eHttp`, `newCustomerId()`.

- [ ] **Step 1: E2를 쓴다** (`OrderFlowE2eTest`)

```kotlin
@Test
fun `E2 주문이 두 저장소에 걸쳐 이어진다`() {
	val customerId = newCustomerId()
	val key = E2eHttp.json(E2eHttp.post("/cart", customerId, CART_BODY).body())["idempotencyKey"].stringValue()

	val res = E2eHttp.post("/orders", customerId, null, mapOf("Idempotency-Key" to key))

	assertEquals(201, res.statusCode())
	val order = E2eHttp.json(res.body())
	val orderId = order["orderId"].stringValue()
	assertEquals("/orders/$orderId", res.headers().firstValue("Location").get())
	assertEquals(0L, E2eStack.redis().exists("cart:$customerId"))
	E2eStack.jdbc { c ->
		// orders: idempotency_key = key 인 행 1개, id = orderId(E2eDb.uuidParam), status 'CREATED',
		// created_at(E2eDb.readInstant) == Instant.parse(order["createdAt"])
		// order_lines: order_id = orderId 인 행 2개
	}
	val fetched = E2eHttp.get("/orders/$orderId", customerId)
	assertEquals(200, fetched.statusCode())
	assertEquals(order, E2eHttp.json(fetched.body()))
	assertEquals(listOf("americano", "cake"), E2eHttp.json(fetched.body())["lines"].map { it["productId"].stringValue() })
}
```
`CART_BODY`는 E1과 같은 장바구니(`americano` 2, `cake` 1)다. 장바구니 저장 직후 바로 주문한다(TTL 10초).

- [ ] **Step 2: E3을 쓴다** (`CartRedisE2eTest`에 추가)

`E3 장바구니가 TTL로 만료된다`: 장바구니를 저장하고 키를 받은 뒤, `redis().exists("cart:$customerId") == 0L`이 될 때까지 0.5초 간격으로 최대 15초(TTL + 5초) 기다린다(넘으면 실패). 그 뒤:
  - `GET /cart` → `200`, `idempotencyKey`·`expiresAt`이 JSON `null`, `lines`가 `[]`, `totalAmount`가 `0`.
  - 받았던 키로 `POST /orders` → `404`, `code`가 `"CART_NOT_FOUND"`.

- [ ] **Step 3: E4를 쓴다** (`MigrationConstraintsE2eTest`)

각 경우를 새 커넥션의 트랜잭션(`autoCommit = false`)에서 실행하고 끝나면 항상 `rollback()`한다. 선행 주문 행은 `E2eDb.newUuid()`·`E2eDb.now()`로 넣는다. 테스트 이름과 기대:
  - `E4 같은 멱등키 주문은 두 번 저장할 수 없다`: 두 번째 `INSERT INTO orders`가 `SQLException`.
  - `E4 수량은 1 이상 99 이하다`: `quantity` 0과 100 각각 `SQLException`.
  - `E4 라인 금액은 단가 곱하기 수량이다`: `unit_price` 4500, `quantity` 2, `line_amount` 9001 → `SQLException`.
  - `E4 라인은 있는 주문만 가리킨다`: 없는 `order_id`(`newUuid()`)로 `order_lines` → `SQLException`.
  - `E4 주문 상태는 허용한 값만 저장된다`: `status` `'UNKNOWN'` → `SQLException`.
  - `E4 대소문자만 다른 멱등키는 다른 키다`: `'E2E-Key'`와 `'e2e-key'` 두 주문이 모두 저장된다.
  - 정상 행(수량 1·99, 금액 일치)은 저장된다는 대조 단언을 같은 테스트 안에 하나씩 둔다. 그래야 실패가 제약 때문인지 SQL 오류 때문인지 구분된다.

- [ ] **Step 4: README에 E2E 실행을 적는다**

실행 절에 `./gradlew e2eTest`(Docker 필요, MySQL·PostgreSQL 두 스택, 각 수 분), 한 DB만 볼 때 `./gradlew e2eTestMysql`을 추가한다.

- [ ] **Step 5: 컴파일을 확인한다**

Run: `./gradlew compileE2eTestKotlin test`
Expected: BUILD SUCCESSFUL

- [ ] **Step 6: 맥에서 전체 E2E를 돌린다 (사용자)**

Run: `./gradlew test e2eTest`
Expected: 단위 테스트 통과, `[mysql]`·`[postgresql]` 각각 E1–E4 전부 PASS, 끝난 뒤 남은 컨테이너·네트워크·볼륨이 없다([E2E 명세](../specs/e2e-test.md) 6장 수용 조건 1–5).

- [ ] **Step 7: 커밋한다**

```bash
git add src/e2eTest README.md
git commit -m "test: 주문 흐름(E2), TTL 만료(E3), 마이그레이션 제약(E4) E2E 시나리오 추가"
```
