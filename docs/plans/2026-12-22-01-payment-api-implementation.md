# 온라인 카드 전액 결제 API Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [x]`) syntax for tracking.

**Goal:** 본인 주문 한 건을 온라인 카드로 전액 결제하고, 승인·거절 이력 조회와 승인 후 순차 재호출을 MySQL과 PostgreSQL에서 검증한다.

**Architecture:** `PaymentService`가 소유권·금액·승인 이력을 확인한 뒤 같은 JVM의 Fake PG를 동기 호출한다. 승인 기록 저장과 `OrderService`의 결제 완료 처리는 하나의 DB 트랜잭션에 참여한다. PG 결과 로그는 DB와 별도로 남겨 실제 호출 결과와 저장 결과를 대조한다.

**Tech Stack:** Kotlin 2.3.21, Java 21, Spring Boot 4.1.1, Web MVC, Jackson, Spring Data JPA, Flyway, MySQL 8.4, PostgreSQL 18, JUnit, Mockito, Testcontainers, Docker Compose.

**Spec:** [결제 API](../specs/payment-api.md), [Fake PG](../specs/fake-pg.md), [데이터 모델 7장](../data-model.md#7-payment-payments), [주문 API](../specs/order-api.md), [E2E 명세](../specs/e2e-test.md).

> 상태: 검토용 초안 · 작성일: 2026-12-22 · 기준 커밋: `9d41f87` · 구현 전
>
> [문서 가이드](../README.md#새-기능을-추가하는-순서)에 따라 결제·Fake PG 명세와 이 계획을 함께 검토한 뒤 구현한다. 체크박스는 해당 작업을 실행하고 확인한 뒤에만 표시한다.

## Global Constraints

- [코드 컨벤션](../conventions.md)을 따른다. `payment → order` 단방향으로 의존한다. 주문 변경은 주문 서비스를 거치고 컨트롤러에는 엔티티를 넘기지 않는다.
- [ADR-0007](../adr/0007-checkout-idempotency-key.md)을 유지한다. 주문 PK와 체크아웃 키는 별개다. 주문과 결제에 같은 키를 사용하며 결제 시도마다 UUID를 새로 발급한다.
- `ONLINE_CARD`만 지원한다. 요청 금액은 0 이상인 KRW 정수다. 승인·저장에는 요청과 대조한 주문 총액을 사용한다. 주문 라인·장바구니·현재 상품가는 다시 계산하지 않는다.
- `Clock`을 주입하고 UTC 시각을 마이크로초로 자른다. 토큰, 고객 정보, 멱등키, 요청·응답 원문은 PG 기록에 넣지 않는다. 토큰은 DB·오류·로그·객체 문자열에서도 제외한다.
- 단위 테스트에는 DB·Redis·Docker가 필요 없다. E2E는 앱 타입을 import하지 않고 HTTP·JDBC·컨테이너 로그로 확인한다. V1·V2와 기존 E1–E4를 유지한다.
- 최초 성능 기준선에서는 PG 대기도 트랜잭션에 포함한다. 동시 승인 방지, 시도별 멱등키, 분할·단독 결제, 실 PG, 자동 재시도와 대사는 [후속 실험](../roadmap.md)이다.

## Review Focus

1. **승인 뒤 1원 차이** — 기존 결제를 반환하기 전에 금액을 대조한다. 422, PG 추가 호출 0건, DB 변경 0건이어야 한다. Task 5·6.
2. **거절 이력과 승인 재호출** — 거절 두 번 후 승인해도 각각 조회할 수 있고, 이후 다른 유효 토큰으로 재호출해도 새 승인이 없어야 한다. Task 2·5·7.
3. **JSON 자동 변환** — `"15000"`, `15000.0`, `null`, 범위 초과를 거절하되 숫자 `0`은 형식 검사를 통과한다. 다른 API의 JSON 설정은 유지한다. Task 6.
4. **PG 승인 후 저장·커밋 예외** — 로그에는 승인 한 건이 남는다. 거절로 덮거나 재승인하지 않고 고정된 500 오류를 반환한다. Task 4·5·6.
5. **소유권과 오류 우선순위** — 타인 주문에 금액까지 틀리면 404, 본인의 다른 주문 키라면 409가 먼저다. 타인의 거절 기록도 조회할 수 없다. Task 5·6·7.

---

## 파일과 실행 순서

아래 파일 표기와 커밋 명령은 저장소 루트 기준이다. 각 셸에서 다음 변수를 한 번 선언한다.

```bash
P=io/github/dudco/paymentplayground
M=src/main/kotlin/$P
T=src/test/kotlin/$P
E=src/e2eTest/kotlin/$P/e2e
D=src/main/resources/db/migration
```

| 작업 | 산출물 | 선행 작업 |
| --- | --- | --- |
| 1 | 주문 상태 전이와 주문 재조회 | 없음 |
| 2 | 두 DB의 V3와 E8 무결성 검사 | 없음 |
| 3 | 결제 엔티티와 저장소 | 2 |
| 4 | 가상 승인·거절·지연 및 독립 로그 | 없음 |
| 5 | 결제 생성·조회 서비스와 오류 변환 | 1, 3, 4 |
| 6 | POST 계약과 E5·E9의 결제 요청 검증 | 5 |
| 7 | GET 계약, E5 완성, E6·E7과 회귀 검증 | 6 |

- [x] 기존 변경이 없는지 `git status -sb`로 확인하고 구현 브랜치 `feat/payment-api`에서 시작한다.
- [x] `./gradlew clean test`로 현재 단위 테스트 72건의 통과를 확인한다. Docker가 실행 중이면 `./gradlew e2eTest`로 두 DB의 기존 테스트 각 10건도 확인한다.
- [x] 각 작업은 실패 확인 → 최소 구현 → 통과 확인 → 중복 정리 후 같은 명령 재실행 → 커밋 순서로 진행한다. 아래 Kotlin 조각은 해당 테스트의 핵심 단언이다.

### Task 1. 주문 결제 완료 처리

**Files**
- 수정 — `$M/order/domain/Order.kt`, `$M/order/service/OrderService.kt`
- 테스트 — `$T/order/domain/OrderTest.kt`, `$T/order/service/OrderServiceTest.kt`

**Interfaces** — 기존 `OrderRepository.findById(UUID)`를 사용한다. `Order.markPaid(at: Instant): Unit`과 `OrderService.markPaid(orderId: UUID, at: Instant): Unit`을 추가한다.

- [x] **RED** — `결제 완료는 최초 승인 시각만 기록한다`에서 생성 직후 주문과 아래 시각을 사용한다.

```kotlin
val at = Instant.parse("2026-12-22T03:10:01.123456789Z")
order.markPaid(at)
assertEquals(OrderStatus.PAID, order.status)
assertEquals(Instant.parse("2026-12-22T03:10:01.123456Z"), order.updatedAt)
assertFailsWith<IllegalStateException> { order.markPaid(at.plusSeconds(1)) }
assertEquals(at.truncatedTo(ChronoUnit.MICROS), order.updatedAt)
```

- [x] **RED** — `OrderServiceTest`에서 `saveDefaultCart()` → `place("customer-001", "key-1")` → `markPaid` 후 `get`과 `place` 재호출이 기존 ID·총액·라인·생성 시각 및 `PAID`를 반환하는지 검사한다. 없는 ID는 `ORDER_NOT_FOUND`다.
- [x] `./gradlew test --tests '*OrderTest' --tests '*OrderServiceTest'`에서 `PAID`와 `markPaid`가 없어 실패하는지 확인한다.
- [x] **GREEN** — enum에 `PAID`를 추가한다. 도메인에서 `check(status == OrderStatus.CREATED)` 후 상태와 `updatedAt`만 바꾼다. 서비스는 `@Transactional` 기본 전파로 기존 트랜잭션에 참여해 주문을 찾아 도메인을 호출한다. 새 트랜잭션을 열어 먼저 커밋하지 않는다.
- [x] 같은 테스트를 다시 실행해 주문 생성·재호출 회귀가 없는지 확인한다.
- [x] `git add "$M/order/domain/Order.kt" "$M/order/service/OrderService.kt" "$T/order/domain/OrderTest.kt" "$T/order/service/OrderServiceTest.kt" && git commit -m "feat: 주문 결제 완료 상태 전이 추가"`

### Task 2. 결제 테이블과 E8 제약 검증

**Files**
- 생성 — `$D/mysql/V3__create_payments.sql`, `$D/postgresql/V3__create_payments.sql`
- 테스트 — `$E/MigrationConstraintsE2eTest.kt`

**Interfaces** — 기존 `inRollback`, `Connection.insertOrder`, `E2eDb.uuidParam()`, `newUuid()`, `now()`를 재사용한다. 두 DB에 [결제 열 10개와 제약](../data-model.md#7-payment-payments)을 같은 의미로 만든다.

- [x] **RED** — `E8 같은 주문에 여러 거절을 남기고 중복 거래는 차단한다`에서 정상 INSERT와 실패 INSERT를 같은 트랜잭션에서 순서대로 실행한다. 테스트 안에 `Connection.insertPayment(orderId: String, status: String, transactionId: String?, amount: Long = 0L)`를 두고 나머지 필드는 상태에 맞춘다.

```kotlin
val id = c.insertOrder()
repeat(2) { c.insertPayment(id, "FAILED", null) }
c.insertPayment(id, "APPROVED", "pg-1")
assertFailsWith<SQLException> { c.insertPayment(id, "APPROVED", "pg-1") }
```

- [x] **RED** — E8의 각 위반을 새 `inRollback`에서 정상 행과 비교한다. 없는 주문 FK, 음수, 미지원·소문자 수단과 상태, 승인 거래 ID·시각 누락, 거절 코드·문구 누락, 공백 문자열, 승인과 거절 필드 혼재를 한 열씩 바꾼다. 거래 ID `pg-A`와 `pg-a`는 서로 다른 주문에서 모두 허용한다. 실패 구문은 항상 마지막에 둔다.
- [x] `./gradlew e2eTest`에서 두 DB 모두 정상 대조군 INSERT가 테이블 부재로 실패하는지 확인한다. SQL 문법이나 환경 오류와 구분한다.
- [x] **GREEN** — UUID는 MySQL `BINARY(16)` / PostgreSQL `uuid`, 시각은 `DATETIME(6)` / `timestamptz`, 금액은 `BIGINT`다. MySQL 수단·상태·거래 ID에는 `utf8mb4_0900_bin`을 지정한다. FK, `order_id` 인덱스, `UNIQUE(method, provider_transaction_id)`를 둔다. `order_id` 단독 UNIQUE는 두지 않는다.
- [x] 결과 조합은 테이블 수준 CHECK로 묶는다. 필수 값은 `IS NOT NULL`과 공백 검사를 함께 적용하고 반대쪽 필드는 `IS NULL`로 검증한다. 주문 총액과의 대조는 Task 5가 담당한다.
- [x] `./gradlew e2eTest`를 다시 실행해 E1–E4와 E8이 양쪽에서 통과하는지 확인한다.
- [x] `git add "$D/mysql/V3__create_payments.sql" "$D/postgresql/V3__create_payments.sql" "$E/MigrationConstraintsE2eTest.kt" && git commit -m "feat: 두 DB에 결제 테이블과 무결성 테스트 추가"`

### Task 3. 결제 결과 모델과 저장소

**Files**
- 생성 — `$M/payment/domain/Payment.kt`, `$M/payment/repository/PaymentRepository.kt`
- 테스트 — `$T/payment/domain/PaymentTest.kt`

**Interfaces** — `PaymentMethod.ONLINE_CARD`, `PaymentStatus.APPROVED`·`FAILED`를 엔티티와 같은 파일에 둔다. 두 팩토리는 `Payment`를 반환한다.

```kotlin
fun approved(orderId: UUID, amount: Long, providerTransactionId: String, approvedAt: Instant, now: Instant): Payment
fun failed(orderId: UUID, amount: Long, failureCode: String, failureMessage: String, now: Instant): Payment
```

- [x] **RED** — `승인과 거절은 서로 다른 필드만 가진다`에서 두 결과의 금액, 상태, 시각, 반대편 필드의 null을 검증한다.

```kotlin
val paid = Payment.approved(id, 15000L, "pg-1", at, at)
assertEquals(PaymentStatus.APPROVED, paid.status)
assertEquals(at.truncatedTo(ChronoUnit.MICROS), paid.approvedAt)
assertNull(paid.failureCode)
val failed = Payment.failed(id, 0L, "CARD_DECLINED", "카드 승인이 거절되었습니다.", at)
assertNull(failed.providerTransactionId)
assertNull(failed.approvedAt)
assertFailsWith<IllegalArgumentException> { Payment.approved(id, -1L, "pg-1", at, at) }
```

- [x] `./gradlew test --tests '*PaymentTest'`에서 타입 부재로 실패하는지 확인한다. 빈 거래 ID와 공백뿐인 거절 코드·문구도 각각 실패 케이스로 둔다.
- [x] **GREEN** — `Payment`는 생성 경로를 팩토리로 제한하고 두 시각을 마이크로초로 자른다. `Order`처럼 UUID 생성 전략과 문자열 enum 매핑(`@JdbcTypeCode(SqlTypes.VARCHAR)`)을 적용한다. 주문은 `orderId: UUID`로 참조한다. 토큰과 멱등키 열은 없다.
- [x] `PaymentRepository : JpaRepository<Payment, UUID>`에 `findAllByOrderIdAndStatus(orderId: UUID, status: PaymentStatus): List<Payment>`를 추가한다. 승인 여러 건을 단건 조회 예외로 숨기지 않는다.
- [x] `./gradlew test --tests '*PaymentTest' e2eTest`로 도메인 테스트와 두 DB의 Hibernate 스키마 검증을 확인한다.
- [x] `git add "$M/payment/domain/Payment.kt" "$M/payment/repository/PaymentRepository.kt" "$T/payment/domain/PaymentTest.kt" && git commit -m "feat: 결제 결과 모델과 승인 내역 조회 추가"`

### Task 4. 온라인 카드 Fake PG

**Files**
- 생성 — `$M/payment/service/OnlineCardPaymentGateway.kt`, `$M/payment/service/FakeOnlineCardPaymentGateway.kt`, `$M/payment/service/FakePgProperties.kt`
- 수정 — `compose.yaml`의 공통 앱 환경 변수
- 테스트 — `$T/payment/service/FakeOnlineCardPaymentGatewayTest.kt`

**Interfaces** — [Fake PG 호출 경계](../specs/fake-pg.md#1-호출-경계)의 타입을 인터페이스 파일에 둔다. `OnlineCardPaymentGateway.approve(command: OnlineCardApprovalCommand): PaymentApprovalResult`의 결과는 `Approved`와 `Declined` 두 가지다. 입력은 `orderId: UUID, amount: Long, paymentToken: String`이다.

- [ ] **RED** — `같은 주문을 두 번 승인하면 서로 다른 거래가 두 건 기록된다`에서 고정 시계, 대기 시간을 수집하는 함수, `payment.fakepg`에 연결한 테스트용 Logback `ListAppender`를 쓴다. 각 테스트 후 appender를 분리한다.

```kotlin
val first = assertIs<PaymentApprovalResult.Approved>(pg.approve(command))
val second = assertIs<PaymentApprovalResult.Approved>(pg.approve(command))
assertNotEquals(first.providerTransactionId, second.providerTransactionId)
assertEquals(listOf(Duration.ofMillis(500), Duration.ofMillis(500)), waits)
assertEquals(2, appender.list.size)
assertFalse(command.toString().contains("fake_approve"))
```

- [ ] **RED** — `fake_decline`은 `Declined("CARD_DECLINED", "카드 승인이 거절되었습니다.")`와 거래 ID가 null인 로그 한 건을 남긴다. 잘못된 토큰은 호출 실패·기록 0건이다. 0ms는 대기 0회, 500ms 거절은 1회다. 대기 함수에서 `MutableClock.now`를 바꿔 대기 후에 시각을 읽는지 확인한다.
- [ ] **RED** — 대기 중 `InterruptedException`을 주입한다. 인터럽트 플래그 복구, 예외 전파, 결과 로그 0건을 확인하고 테스트 스레드의 플래그를 `finally`에서 해제한다. 설정 바인딩은 작은 `ApplicationContextRunner`로 기본값과 `-1ms`, `bad` 기동 실패를 검증한다.
- [ ] `./gradlew test --tests '*FakeOnlineCardPaymentGatewayTest'`에서 새 타입 부재로 실패하는지 확인한다.
- [ ] **GREEN** — `@ConfigurationProperties("payment-playground.fake-pg")`의 `delay: Duration = Duration.ZERO`에 음수 방지 검사를 둔다. 기존 설정 스캔을 쓴다. 공통 앱 환경에 `PAYMENT_PLAYGROUND_FAKE_PG_DELAY: ${FAKE_PG_DELAY:-0ms}`를 추가해 서로 다른 지연으로 실행할 수 있게 한다.
- [ ] 구현체에 `Clock`, 설정과 대기 함수 `(Duration) -> Unit`을 전달한다. Spring 생성자는 실제 대기를 연결하고 단위 테스트는 대기 함수를 대체한다. 직접 입력 검증 → 대기 → 시각·결과 결정 → 결과 로그 한 줄 → 반환 순서를 지킨다. 상태 조회, 중복 제거, 재시도는 하지 않는다.
- [ ] JSON 로그 메시지의 키가 정확히 `orderId, amount, result, providerTransactionId, decidedAt`인지 파싱해 확인한다. 결과·시각은 반환값과 맞고 원문 토큰은 없어야 한다. `./gradlew test --tests '*FakeOnlineCardPaymentGatewayTest'`와 `FAKE_PG_DELAY=500ms docker compose --profile mysql config`로 테스트 통과와 설정 치환을 확인한다.
- [ ] `git add "$M/payment/service/OnlineCardPaymentGateway.kt" "$M/payment/service/FakeOnlineCardPaymentGateway.kt" "$M/payment/service/FakePgProperties.kt" "$T/payment/service/FakeOnlineCardPaymentGatewayTest.kt" compose.yaml && git commit -m "feat: 승인과 거절을 독립 기록하는 온라인 카드 Fake PG 추가"`

### Task 5. 결제 서비스와 트랜잭션 경계

**Files**
- 생성 — `$M/payment/service/PaymentService.kt`, `$M/payment/domain/PaymentErrors.kt`
- 수정 — `$M/support/DomainExceptions.kt`, `$M/support/ApiExceptionHandler.kt`
- 테스트 — `$T/payment/service/PaymentServiceTest.kt`, `$T/payment/repository/InMemoryPaymentRepository.kt`, `$T/support/ApiExceptionHandlerTest.kt`

**Interfaces** — Task 1의 `OrderService`, 기존 `OrderRepository`, Task 3의 `PaymentRepository`, Task 4의 Gateway, `TransactionTemplate`, `Clock`을 사용한다. 공개 타입은 `PaymentService.kt`에 둔다.

```kotlin
fun create(customerId: String, idempotencyKey: String, command: PaymentCommand): CreatePaymentResult
fun get(customerId: String, paymentId: String): PaymentResult
```

`PaymentCommand(orderId: UUID, amount: Long, method: String, paymentToken: String)`는 토큰을 출력하지 않는다. `CreatePaymentResult(payment: PaymentResult, created: Boolean)`에서 `created`는 새 행을 만들었는지 나타낸다. `PaymentResult`는 [응답 필드 10개](../specs/payment-api.md#4-결제-결과와-재호출)를 UUID 문자열, 상태·수단 문자열, `Long`, `Instant` 및 nullable 결과 필드로 제공한다.

- [ ] **RED** — `InMemoryOrderRepository`와 같은 방식으로 결제 저장소 대역을 만든다. `save`에서 UUID를 부여하며 `saved`, ID·주문별 조회, 저장 실패 주입을 제공한다. 기존 `OrderServiceTest`의 조립 방식을 재사용해 실제 주문 서비스와 대역 저장소를 연결한다.
- [ ] **RED** — `거절 두 번 후 승인과 재호출을 구분한다`에서 같은 키와 15,000원 주문으로 거절 2회 → 승인 → 거절 토큰으로 재호출한다. 거절 후에는 주문의 `updatedAt`이 달라지지 않아야 한다.

```kotlin
assertEquals(listOf("FAILED", "FAILED", "APPROVED"), payments.saved.map { it.status.name })
assertEquals(3, payments.saved.map { it.id }.distinct().size)
assertTrue(approval.created)
assertFalse(replay.created)
assertEquals(approval.payment, replay.payment)
assertEquals(3, gatewayCalls.size)
assertTrue(gatewayCalls.all { it.amount == 15000L })
assertEquals("FAILED", service.get(customer, firstDecline.payment.paymentId).status)
```

- [ ] **RED** — 아래 각 행에 대해 예외의 `code` 또는 반환 ID, 호출 전후 PG 호출 수·결제 행 수·주문 상태와 시각을 비교한다. 모든 행에서 추가 호출과 변경은 0건이다.

| 입력 또는 저장 상태 | 기대 결과 |
| --- | --- |
| 없는 키 또는 타인 키 + 14,999원 | `ORDER_NOT_FOUND` |
| 같은 고객의 다른 주문 키 + 14,999원 | `IDEMPOTENCY_KEY_MISMATCH` |
| 최초·거절 후·승인 후에 14,999원 또는 15,001원 | `PAYMENT_AMOUNT_MISMATCH` |
| `PAID`인데 승인 0건·2건·다른 승인 금액, 또는 `CREATED`인데 승인 존재 | `PAYMENT_STATE_CONFLICT` |
| 타인의 승인·거절 ID, 없는 ID, UUID 형식 오류로 조회 | `PAYMENT_NOT_FOUND` |
| 본인 승인·거절 ID로 조회 | 해당 시도의 ID와 원래 결과 |

- [ ] **RED** — `승인 직후 저장 실패는 거절이 아니다`에서 실제 Fake PG와 저장 실패 대역을 조합한다. 승인 로그 1건, 저장 시도 1회, 추가 승인·거절 0건과 `PAYMENT_PROCESSING_ERROR`를 확인한다. 별도 테스트에서 Gateway 예외, 트랜잭션 관리자의 `commit` 예외도 주입한다. `NoOpTransactionManager`로 실제 DB 롤백을 입증했다고 판단하지 않는다.
- [ ] **RED** — `ApiExceptionHandlerTest`의 기존 probe에 새 공통 처리 오류를 던지는 경로를 추가한다. `status().isInternalServerError()`와 고정된 코드·문구만 응답하는지 검사한다. `./gradlew test --tests '*PaymentServiceTest' --tests '*ApiExceptionHandlerTest'`에서 미구현 타입 또는 매핑 실패를 확인한다.
- [ ] **GREEN** — `support`에는 범용 `ProcessingException(code: String, message: String)`과 500 매핑만 추가한다. `PaymentErrors.kt`의 오류 함수에서 표의 코드를 기존 404·409·422 타입과 새 500 타입에 연결한다. 주문을 찾지 못하면 기존 `orderNotFound()`를 쓴다. 주문 패키지의 키 불일치 문구는 장바구니용이므로 결제에는 [명세 6장](../specs/payment-api.md#6-단건-조회와-오류)의 문구를 쓴다.
- [ ] **GREEN** — `create`의 단일 `TransactionTemplate.execute` 안에서 키로 주문 조회 → 소유자 → 주문 ID → 금액 → 승인 목록 순서로 검사한다. `PAID`이며 정확한 금액의 승인 한 건이면 기존 결과를 반환한다. `CREATED`이고 승인 0건이면 주문 총액으로 PG를 한 번 호출한다. 나머지는 충돌이다.
- [ ] 승인 시 `Payment.approved` 저장과 `OrderService.markPaid(orderId, approvedAt)`를 수행한다. 거절은 `Payment.failed`만 저장한다. `get`은 UUID 파싱 후 결제와 연결된 주문의 고객을 검사한다. 결과 변환은 트랜잭션 안에서 끝낸다.
- [ ] 두 경로에서 서비스가 트랜잭션 실행 바깥에서 오류를 변환해 커밋 예외까지 처리한다. 기존 `DomainException`은 그대로 전파한다. PG 예외와 DB·트랜잭션 오류는 `PAYMENT_PROCESSING_ERROR`와 고정 문구 `결제 처리 결과를 확인할 수 없습니다.`로 변환한다. 원본 예외 메시지나 명령 객체를 출력하지 않는다.
- [ ] 같은 테스트 명령으로 통과를 확인하고 예외 경로에서 자동 재호출이나 `FAILED` 저장이 없는지 재검토한다.
- [ ] `git add "$M/payment/service/PaymentService.kt" "$M/payment/domain/PaymentErrors.kt" "$M/support/DomainExceptions.kt" "$M/support/ApiExceptionHandler.kt" "$T/payment/service/PaymentServiceTest.kt" "$T/payment/repository/InMemoryPaymentRepository.kt" "$T/support/ApiExceptionHandlerTest.kt" && git commit -m "feat: 주문 금액 검증과 결제 승인·거절·재조회 처리"`

### Task 6. POST /payments 및 E5·E9

**Files**
- 생성 — `$M/payment/controller/PaymentApi.kt`, `$M/payment/controller/PaymentController.kt`
- 테스트 — `$T/payment/controller/PaymentControllerTest.kt`, `$E/PaymentFlowE2eTest.kt`

**Interfaces** — Task 5의 `create`를 호출한다. `PaymentController.create(customerId: String, idempotencyKey: String, request: CreatePaymentRequest): ResponseEntity<PaymentResponse>`, `PaymentResponse.from(result: PaymentResult): PaymentResponse`를 제공한다.

- [ ] **RED** — E5·E9를 먼저 작성한다. `newCustomerId()`, `E2eHttp`, `CART_BODY`로 아메리카노 2개와 케이크 1개를 주문한다. 주문 응답에서 키와 ID를 가져오고 총액 15,000원을 확인한다. `./gradlew e2eTestMysql --tests '*PaymentFlowE2eTest'`에서 POST 결제 경로가 없어 201 검사가 실패하는지 본다.
- [ ] **RED** — `OrderControllerTest`와 같은 `@WebMvcTest`, 고객 resolver 설정, `@MockitoBean`을 사용한다. `금액은 JSON 정수만 허용한다`에서 아래 값을 본문에 JSON 리터럴 그대로 넣는다.

```kotlin
for (raw in listOf("null", "-1", "\"15000\"", "15000.0", "9223372036854775808", "true")) {
	postWithAmount(raw).andExpect(status().isBadRequest())
		.andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
}
verifyNoInteractions(paymentService)
```

- [ ] **RED** — 헤더 누락·공백, 필수 필드 누락, 미정의 필드, 잘못된 JSON·UUID·수단·토큰은 400이다. 유효한 요청에서는 헤더 앞뒤 공백을 제거하고 숫자 0과 `Long.MAX_VALUE`를 서비스까지 그대로 전달한다. 승인 재호출도 검증을 건너뛰지 않는다. `./gradlew test --tests '*PaymentControllerTest'`로 새 컨트롤러 부재를 확인한다.
- [ ] **GREEN** — `CreatePaymentRequest(orderId: String, amount: Long, method: String, paymentToken: String)`에만 Jackson 트리 기반 검증을 적용한다. 예를 들어 요청 전용 `@JsonCreator(mode = DELEGATING)` 팩토리에서 키 집합, 문자열 타입, 정수 노드와 Long 범위, 허용 토큰 두 가지를 확인한다. UUID는 표준 하이픈 형식까지 확인한다. 전역 변환 옵션을 바꾸지 않는다.
- [ ] 검증한 요청을 `PaymentCommand`로 변환한다. 승인·거절 신규 생성은 201과 `Location: /payments/{paymentId}`, 기존 승인은 200이며 Location이 없다. [명세의 두 응답](../specs/payment-api.md#4-결제-결과와-재호출)과 필드 집합 및 명시적 null까지 비교한다. 404·409·422·500은 공통 오류 본문으로 확인한다.
- [ ] 정상·거절·형식 오류·500 응답 및 캡처한 애플리케이션 로그에 가상 토큰과 잘못된 입력 표식이 없는지 검증한다. 요청과 두 Command의 `toString()`도 확인한다. 필수 필드 이름을 제외하고 거부한 값을 메시지에 넣지 않는다.
- [ ] **E5** — 최초 승인과 같은 키 재호출의 ID·금액·시각을 비교한다. JDBC로 `payments` 승인 1건과 주문 `PAID`를 확인한다. `E2eStack.appLogs()`에서 `payment.fakepg` 로그의 JSON 부분만 파싱하고 해당 주문 ID로 필터링해 승인 한 건의 거래 ID·금액·시각을 DB와 대조한다. 로그 수집 실패는 0건으로 간주하지 않는다.
- [ ] **E9** — 미결제 → 거절 → 승인 순서에서 각 상태마다 14,999원·15,001원을 요청한다. 422와 `PAYMENT_AMOUNT_MISMATCH`, PG 이벤트 수·DB 행 수·주문 상태·`updated_at` 불변을 확인한다. 마지막 15,000원 재호출은 200과 기존 결제 ID다.
- [ ] `./gradlew test --tests '*PaymentControllerTest' e2eTest`로 양쪽 DB와 MVC 테스트를 확인한다. E2E 보조 함수는 이 테스트 파일 안에 두고 `E2eDb.uuidParam()`·`readInstant()`를 재사용한다.
- [ ] `git add "$M/payment/controller/PaymentApi.kt" "$M/payment/controller/PaymentController.kt" "$T/payment/controller/PaymentControllerTest.kt" "$E/PaymentFlowE2eTest.kt" && git commit -m "feat: 온라인 카드 결제 요청과 금액 불일치 검증 추가"`

### Task 7. GET /payments/{paymentId} 및 구매 흐름 검증

**Files**
- 수정 — `$M/payment/controller/PaymentController.kt`
- 테스트 — `$T/payment/controller/PaymentControllerTest.kt`, `$E/PaymentFlowE2eTest.kt`
- 구현 완료 후 갱신 — `README.md`, `docs/README.md`, `docs/prd.md`, `docs/data-model.md`, `docs/roadmap.md`, `docs/specs/order-api.md`, `docs/specs/e2e-test.md`, `docs/specs/payment-api.md`, `docs/specs/fake-pg.md`

**Interfaces** — `PaymentController.get(customerId: String, paymentId: String): PaymentResponse`는 Task 5의 `get`과 Task 6의 `PaymentResponse.from`을 재사용한다.

- [ ] **RED** — `본인 결제 조회에는 고객 헤더만 필요하다`를 작성한다. 아래 `get`은 MockMvc 요청 빌더다. 고객 헤더 누락은 400, 잘못된 UUID·없는 결제·타인 결제는 같은 404 본문이다.

```kotlin
mockMvc.perform(get("/payments/$paymentId").header("X-Customer-ID", customer))
	.andExpect(status().isOk())
	.andExpect(header().doesNotExist("Location"))
	.andExpect(jsonPath("$.paymentId").value(paymentId))
```

- [ ] **E5 완성** — `Location`으로 결제를 조회해 최초 응답과 JSON 전체를 비교한다. 주문 GET과 기존 키로 주문 POST도 원래 주문 ID와 `PAID`를 반환해야 한다. 이때 새 PG 이벤트가 생기지 않는다.
- [ ] **E6** — 거절은 201과 `FAILED`, 주문은 `CREATED`다. 같은 키로 승인하면 새 ID와 `APPROVED`를 받는다. 두 ID로 각각 조회하고 PG 기록 및 DB에 거절 1건과 승인 1건이 남는지 확인한다.
- [ ] **E7** — 다른 고객이 POST·GET할 때 404, 같은 고객의 두 주문에서 ID와 키를 엇갈리게 보내면 409다. 잘못된 금액까지 함께 보내 오류 순서를 확인한다. 승인과 거절 모두 타인 조회를 차단한다. 전후 DB와 PG 결과는 동일하다.
- [ ] `./gradlew test --tests '*PaymentControllerTest'`에서 본인 조회가 404로 실패하는지 확인한다.
- [ ] **GREEN** — `@CurrentCustomer`와 문자열 경로 변수를 받아 서비스에 전달한다. 필수 멱등키 헤더는 POST에만 둔다. `./gradlew test --tests '*PaymentControllerTest' e2eTest`로 새 조회와 E5–E9를 검증한다.
- [ ] **회귀 검증** — `./gradlew clean build e2eTest`를 실행한다. `build/test-results/{test,e2eTestMysql,e2eTestPostgresql}`의 XML에서 실패·오류·건너뜀 0건, 두 DB 모두 E1–E9 실행을 확인한다. 테스트 수와 시나리오 수는 다르므로 이름까지 확인한다.
- [ ] **문서 정리** — 검증된 동작만 반영한다. 루트 README에 주문·결제 경로와 Fake PG 지연 설정을 추가한다. 주문 명세에서 결제 후 재호출은 현재 상태를 반환한다고 명시한다. E2E 명세의 범위·시나리오·수용 조건을 E9까지 늘린다. PRD·데이터 모델·로드맵·문서 색인과 두 명세의 상태를 실제 검토·구현 결과에 맞춘다.
- [ ] `git add "$M/payment/controller/PaymentController.kt" "$T/payment/controller/PaymentControllerTest.kt" "$E/PaymentFlowE2eTest.kt" README.md docs/README.md docs/prd.md docs/data-model.md docs/roadmap.md docs/specs/{order-api,e2e-test,payment-api,fake-pg}.md` 후 `git diff --cached --check`로 확인한다.
- [ ] `git commit -m "feat: 본인 결제 조회와 두 DB의 구매 흐름 검증 완성"`

## 완료 판정

기본 구매 한 건에서 **거절 → 승인 → 승인 재호출** 결과가 HTTP 201 → 201 → 200, PG 승인 1건, 결제 행 2건, 주문 `PAID`로 일치해야 한다. 잘못된 금액과 타인 요청은 이 결과를 바꾸지 않는다. 두 DB에서 같은 결과를 확인한 뒤 [성능 측정 환경 구축](../roadmap.md#2-측정-환경-구축)으로 넘어간다. 동시성 보장과 장애 복구는 이번 완료 판정에 포함하지 않는다.
