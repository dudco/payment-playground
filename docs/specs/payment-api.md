# 결제 API 명세

> 상태: 구현됨 · 작성일: 2026-12-20 · 최종 갱신일: 2026-12-22

[로드맵 1단계](../roadmap.md#1-기본-api-완성)에서 고객이 자신의 주문 한 건을 온라인 카드로 전액 결제하고 결과를 조회하는 계약이다. [주문 API](order-api.md)와 같은 체크아웃 멱등키를 쓰고, [Fake PG](fake-pg.md)가 승인 또는 거절을 동기적으로 반환한다.

## 1. 범위와 식별자

| 메서드 | 경로 | 용도 |
| --- | --- | --- |
| `POST` | `/payments` | 한 번의 결제 시도를 기록하거나 이미 승인된 결제를 반환한다. |
| `GET` | `/payments/{paymentId}` | 현재 고객의 결제 시도 한 건을 조회한다. |

- `Idempotency-Key`는 장바구니에서 발급한 구매 단위 키다. [ADR-0007](../adr/0007-checkout-idempotency-key.md)에 따라 승인까지 같은 값을 사용한다. 장바구니가 삭제되거나 만료돼도 주문에 저장된 키를 쓴다.
- `orderId`는 주문 생성 시 발급한 별도 UUID다. 주문 PK와 체크아웃 멱등키를 분리해 유지한다. 같은 고객의 다른 주문 키를 잘못 보낸 경우를 검출하기 위해 두 값을 함께 받는다.
- `paymentId`는 승인 또는 명시적 거절이 확정된 **시도 한 건**의 UUID다. 거절 후 재시도하면 새 ID가 생긴다. 승인 후 재호출하면 기존 ID가 유지된다.
- `providerTransactionId`는 PG가 승인할 때 발급하는 거래 ID다. 내부 결제 ID와 구분한다.

이번 범위는 순차 요청과 가상 데이터로 한정한다. 오프라인 카드 승인 접수와 포인트 차감은 [ADR-0001](../adr/0001-payment-gateway-by-method.md)에 따라 각 수단을 추가할 때 명세한다. 실제 PG 통신, 분할 결제, 취소, 웹훅, 동시성 제어와 자동 복구는 후속 실험이다.

## 2. 패키지와 책임

[코드 컨벤션](../conventions.md)에 따라 `payment → order` 방향으로만 의존한다.

| 위치 | 책임 |
| --- | --- |
| `payment/controller/PaymentController.kt` | `@CurrentCustomer`, 헤더와 본문 검증, HTTP 상태와 `Location` 선택 |
| `payment/controller/PaymentApi.kt` | `CreatePaymentRequest`, `PaymentResponse.from(result)`. 요청 토큰을 문자열 출력에서 제외 |
| `payment/service/PaymentService.kt` | `PaymentCommand`, `PaymentResult`, `CreatePaymentResult(payment, created)`. 소유권·주문 ID 확인, 요청 금액 대조, 멱등성 확인, 승인 요청과 트랜잭션 조정 |
| `payment/service/OnlineCardPaymentGateway.kt` | 온라인 카드 승인 인터페이스와 입력·결과 타입. 구현체는 [Fake PG 설계](fake-pg.md) 참조 |
| `payment/domain/Payment.kt`, `PaymentErrors.kt` | 결제 결과별 생성 규칙, 상태별 필드 검증, 오류 정의 |
| `payment/repository/PaymentRepository.kt` | 결제 저장, ID 조회, 주문별 승인 내역 조회 |
| `order/service/OrderService.kt`, `order/domain/Order.kt` | 주문 서비스가 같은 트랜잭션에서 주문의 `CREATED → PAID` 전이를 요청하고 주문 도메인이 상태를 검증 |

주문 조회에는 `OrderRepository` 인터페이스를 읽기 전용으로 사용할 수 있다. 결제 서비스는 주문을 직접 수정하지 않는다. 주문 패키지에 결제 엔티티나 PG 타입을 전달하지 않는다.

## 3. 결제 요청

[주문 응답 예시](order-api.md#주문-응답-본문)의 고객, 주문 ID, 멱등키를 사용한다. 클라이언트는 고객에게 표시한 주문 총액 `totalAmount`를 `amount`로 보낸다.

```http
POST /payments HTTP/1.1
Content-Type: application/json
X-Customer-ID: customer-001
Idempotency-Key: 6f1c2a52-6c0e-4c55-9a43-6a6f0f6a8f10

{
  "orderId": "0b5d1c1e-3f7a-4a0e-9a59-2f8f3f1d7c11",
  "amount": 15000,
  "method": "ONLINE_CARD",
  "paymentToken": "fake_approve"
}
```

| 입력 | 규칙 |
| --- | --- |
| `X-Customer-ID` | 필수. 기존 고객 resolver가 앞뒤 공백을 제거한다. 현재는 인증 없이 헤더를 신뢰한다. |
| `Idempotency-Key` | 필수. 앞뒤 공백 제거 후 빈 값은 거절한다. 주문 API처럼 별도 UUID 파싱 없이 대소문자를 구분해 대조한다. |
| `orderId` | 필수 UUID 문자열. 주문 응답의 `orderId`를 보낸다. |
| `amount` | 필수. 고객이 확인한 전액(KRW 원 단위). 0 이상이며 Kotlin `Long` 범위에 드는 JSON 정수만 허용한다. |
| `method` | 필수. 이번 단계에서는 정확히 `ONLINE_CARD`만 허용한다. |
| `paymentToken` | 필수. 가상 입력 `fake_approve`, `fake_decline`만 허용한다. 실제 카드 정보나 실제 PG 토큰을 보내지 않는다. |

본문은 `orderId`, `amount`, `method`, `paymentToken` 네 필드를 각각 한 번씩 받는다. 필드 중복·누락, null, 타입·범위 오류, 미정의 필드는 `400 VALIDATION_ERROR`로 거절한다. 문자열 `"15000"`이나 소수 `15000.0`을 정수로 변환하지 않는다.

**결제 서비스는 요청의 `amount`와 저장된 주문의 `totalAmount`가 일치할 때만 결제를 처리한다.** PG에 전달하고 결제 행에 저장할 금액은 주문 총액을 사용한다. 상품 가격이나 장바구니를 다시 조회하지 않는다. 주문 없는 결제와 분할 결제는 [후속 실험](../roadmap.md#결제-대상과-결제-방식-확장)에서 다룬다.

## 4. 결제 결과와 재호출

새 결제 시도를 저장하면 승인·거절 모두 `201 Created`와 `Location: /payments/{paymentId}`를 반환한다. **결제 성공 여부는 본문의 `status`로 판단한다.** 기존 승인 재호출과 단건 조회는 `200 OK`와 저장된 결제 본문을 반환한다. `Location`은 최초 생성 응답에만 붙인다.

### 승인 예시

```json
{
  "paymentId": "dceab547-0cdc-4cfc-b3a8-9e552d965a34",
  "orderId": "0b5d1c1e-3f7a-4a0e-9a59-2f8f3f1d7c11",
  "method": "ONLINE_CARD",
  "status": "APPROVED",
  "amount": 15000,
  "providerTransactionId": "f122c830-88ea-46cb-a067-67ff083463dc",
  "approvedAt": "2026-12-20T03:10:01.123456Z",
  "failureCode": null,
  "failureMessage": null,
  "createdAt": "2026-12-20T03:10:01.123457Z"
}
```

### 거절 예시

아직 승인되지 않은 주문에 `fake_decline`을 보내면 다음과 같은 결과를 받는다.

```json
{
  "paymentId": "d515fc52-3b72-4b9e-9055-87ad80123534",
  "orderId": "0b5d1c1e-3f7a-4a0e-9a59-2f8f3f1d7c11",
  "method": "ONLINE_CARD",
  "status": "FAILED",
  "amount": 15000,
  "providerTransactionId": null,
  "approvedAt": null,
  "failureCode": "CARD_DECLINED",
  "failureMessage": "카드 승인이 거절되었습니다.",
  "createdAt": "2026-12-20T03:10:00.123456Z"
}
```

예시의 두 결제는 같은 주문에서 **거절 → 승인** 순서로 발생했다. 각 응답은 위 필드를 모두 포함하고 해당하지 않는 값은 `null`이다. 시각은 UTC ISO 8601, 최대 마이크로초 정밀도다. 응답에 토큰, 멱등키, 고객 ID나 PG 원문을 싣지 않는다.

| 요청 직전 상태 | 요청 결과 | PG 호출 | 새 결제 행 | 응답 | 요청 후 주문 |
| --- | --- | ---: | ---: | --- | --- |
| `CREATED`, 승인 없음 | 승인 | 1 | 1 | 201 · `APPROVED` | `PAID` |
| `CREATED`, 승인 없음 | 거절 | 1 | 1 | 201 · `FAILED` | `CREATED` |
| `CREATED`, 과거 거절만 있음 | 재시도 | 1 | 1 | 201 · 새 시도의 결과 | 승인 시에만 `PAID` |
| `PAID`, 정상 승인 1건 | 같은 주문·키·금액 재호출 | 0 | 0 | 200 · 기존 `APPROVED` | `PAID` |
| `CREATED` 또는 `PAID` | 주문·키 일치, 요청 금액 불일치 | 0 | 0 | 422 · `PAYMENT_AMOUNT_MISMATCH` | 변경 없음 |

승인 후 주문·키·금액이 같으면 다른 **유효한** 가상 토큰을 보내도 기존 승인을 반환한다. 거절 뒤 같은 본문을 반복해도 매번 새 시도다. 이 키는 거절 응답의 중복 저장을 막지 않는다. 의도하지 않은 재시도를 피하기 위해 클라이언트는 거절 뒤 사용자가 다시 결제를 요청한 경우에만 새 시도를 시작한다.

## 5. 처리 순서와 트랜잭션

1. 헤더와 요청 형식을 먼저 검증한다. 재호출도 같은 검증을 거친다.
2. 결제 서비스에서 DB 트랜잭션을 시작한다. 키로 주문을 찾고 소유권을 확인한다. 주문이 없거나 다른 고객의 주문이면 같은 404를 반환한다. 본인 주문이지만 본문의 `orderId`와 다르면 409를 반환한다.
3. `PaymentCommand.amount`와 주문의 `totalAmount`를 비교한다. 다르면 최초 요청, 거절 후 재시도, 승인 후 재호출 모두 422로 중단한다. 주문과 결제 기록은 변경하지 않는다.
4. 주문의 승인 내역을 읽는다. `PAID`이고 주문 총액과 일치하는 승인 한 건만 있으면 그대로 반환한다. `CREATED`이고 승인이 없으면 진행한다. 그 외 조합은 정합성 오류로 중단한다.
5. 주문 ID와 총액, 가상 토큰으로 Gateway를 한 번 호출한다. 최초 성능 기준선에서는 PG 대기도 트랜잭션에 포함한다. [로드맵 5단계](../roadmap.md#5-db와-트랜잭션-최적화)에서 경계를 분리해 비교한다.
6. 명시적 거절은 `FAILED`로 저장하고 정상 커밋한다. 승인 시에는 `APPROVED` 저장과 `OrderService`를 통한 주문 상태·`updatedAt` 변경을 한 트랜잭션에서 커밋한다. 결제 저장 규칙은 [데이터 모델 7장](../data-model.md#7-payment-payments)을 따른다.
7. 커밋 성공 후에만 생성 응답을 보낸다. 결제 시도는 이후 수정하지 않는다. 승인 후 `GET /orders/{orderId}` 및 같은 키의 `POST /orders`는 동일한 주문 ID와 현재 상태 `PAID`를 반환한다.

**보장 범위** — DB 롤백으로 PG 승인까지 취소되지는 않는다. PG 승인 후 DB 저장 실패, 커밋 결과 불명, 응답 유실을 명시적 거절로 기록하지 않는다. 주문이 `CREATED`여도 PG 승인이 없다는 증거는 아니다. 결과가 불명확하면 자동 재승인을 중단하고 실험 기록을 대조한다. 동시 요청은 둘 다 승인 내역 검사를 통과할 수 있다. 이 두 문제는 이번 단계에서 해결하지 않는다.

## 6. 단건 조회와 오류

`GET /payments/{paymentId}`는 `X-Customer-ID`만 필요하다. 결제와 연결된 주문의 소유자를 확인한다. 승인과 거절 모두 조회할 수 있으며, 이후 다른 시도가 성공해도 과거 거절 기록은 달라지지 않는다. 조회 시 PG를 호출하지 않는다.

```http
GET /payments/dceab547-0cdc-4cfc-b3a8-9e552d965a34 HTTP/1.1
X-Customer-ID: customer-001
```

| HTTP | 코드 | 조건 |
| --- | --- | --- |
| 400 | `VALIDATION_ERROR` | 필수 헤더 누락·공백, 잘못된 JSON, 본문 규칙 위반 |
| 404 | `ORDER_NOT_FOUND` | POST의 키에 해당하는 주문이 없거나 타인 소유 |
| 404 | `PAYMENT_NOT_FOUND` | GET의 ID가 UUID 형식이 아니거나 결제가 없거나 타인 소유 |
| 409 | `IDEMPOTENCY_KEY_MISMATCH` | POST의 키로 찾은 본인 주문과 요청한 주문 ID가 다름 |
| 409 | `PAYMENT_STATE_CONFLICT` | 저장된 주문 상태와 승인 건수가 모순되거나 기존 승인 금액이 주문 총액과 다름 |
| 422 | `PAYMENT_AMOUNT_MISMATCH` | 유효한 요청 금액이 해당 주문의 총액과 다름 |
| 500 | `PAYMENT_PROCESSING_ERROR` | PG 내부 예외나 결제 처리 중 DB 오류로 결과를 확정해 응답할 수 없음 |

오류 본문은 공통 `code`, `message` 형식이다. 두 404는 각각 같은 코드 내에서 소유권과 존재 여부를 구분하지 않는 고정 메시지를 쓴다. 키가 일치하지 않을 때는 다음과 같이 반환한다.

```json
{"code":"IDEMPOTENCY_KEY_MISMATCH","message":"주문과 결제 요청이 일치하지 않습니다."}
```

예를 들어 15,000원 주문에 `amount`를 `14999`로 보내면 다음 오류를 반환한다. 클라이언트는 주문을 다시 조회하고 고객이 금액을 확인한 뒤에만 재요청한다.

```json
{"code":"PAYMENT_AMOUNT_MISMATCH","message":"요청 금액이 주문 총액과 일치하지 않습니다."}
```

400·404·409·422는 승인 호출 전에 반환한다. 500은 오류 응답을 보낼 수 있는 경우에 한하며, 결제 처리 실패를 공통 형식으로 변환하는 매핑을 사용한다. 내부 예외, 입력값, 원본 요청·응답과 토큰은 오류 메시지나 로그에 남기지 않는다([PRD 7장](../prd.md#7-보안-및-개인정보-정책)).

## 7. 테스트 수용 조건

단위 테스트는 실제 DB·Redis 없이 실행한다. [E2E 환경](e2e-test.md)에서는 기존 E1–E4와 아래 시나리오를 함께 실행해 두 DB에서 같은 결과를 확인한다.

| 구분 | 검증할 내용 |
| --- | --- |
| 컨트롤러 | 필수 헤더·본문, 중복 필드, 잘못된 토큰, `amount` 누락·null·음수·문자열·소수·Long 범위 초과는 400. 201과 Location, 200 재호출, 오류 본문 및 로그에 입력값이 없는지 확인 |
| 서비스·도메인 | 소유권과 키 대조, 상태 충돌 시 PG 미호출, 주문 총액 전달, 거절 뒤 재시도, 승인 재호출 시 PG 호출 수 불변 |
| Fake PG | [승인·거절·지연 및 독립 기록 테스트](fake-pg.md#5-테스트-수용-조건) |
| E5 승인 | 장바구니 → 주문 → 승인 → 같은 키 재호출 → 결제·주문 조회. 최초 201, 이후 200, 동일 결제 ID·시각, PG 승인 기록과 DB 승인 행 각각 한 건, 주문 `PAID`, 총액 일치 |
| E6 거절 후 승인 | 거절 뒤 주문 `CREATED`와 거절 기록을 확인한다. 같은 키로 승인하면 서로 다른 결제 ID 두 개, `FAILED` 한 건과 `APPROVED` 한 건, 과거 거절 조회 가능 |
| E7 접근 제한 | 다른 고객으로 결제 요청·조회 시 404, 본인의 다른 주문과 키 조합은 409. 주문 상태와 결제 행 수 불변 |
| E8 DB 제약 | 없는 주문 FK, 잘못된 상태·소문자, 음수 금액, 결과 필드 모순, 같은 PG 거래 ID 중복 삽입 거절. 같은 주문의 여러 거절은 허용 |
| E9 금액 대조 | 15,000원 주문에 14,999원과 15,001원을 각각 보낸다. 최초 요청·거절 후·승인 후 모두 422와 `PAYMENT_AMOUNT_MISMATCH`를 받고 PG 호출 수, 결제 행 수, 주문 상태·시각은 그대로다. 정확한 금액으로 승인 후 재호출하면 200과 기존 결제 ID를 받는다. |
