# 주문·결제 데이터 모델

> 문서 역할과 갱신 원칙은 [문서 가이드](README.md)를 따른다. 기능별 API 계약은 [기능 스펙](specs/), 제품 범위는 [PRD](prd.md)를 기준으로 한다.

## 1. 목적

이 문서는 상품·장바구니·주문·결제의 저장 모델과 데이터 보존 기준을 정의한다. 상품은 코드 내 Mock 카탈로그로만 존재하고([ADR-0005](adr/0005-product-api-mock-catalog.md)), 장바구니는 Redis([ADR-0003](adr/0003-cart-in-redis-with-ttl.md), [ADR-0006](adr/0006-cart-per-customer.md), [ADR-0007](adr/0007-checkout-idempotency-key.md)), 주문·결제는 MySQL 또는 PostgreSQL에 JPA로 저장한다([ADR-0008](adr/0008-mysql-and-postgresql-instead-of-sqlite.md)). RDB 스키마는 Flyway SQL 마이그레이션으로만 만들고 바꾼다([ADR-0004](adr/0004-flyway-schema-migration.md)). 이 문서의 필드·제약이 바뀌면 두 DB 폴더에 같은 버전의 마이그레이션 파일을 함께 추가한다.

금액은 KRW 최소 단위인 정수로 저장한다. 통화 변환은 지원하지 않는다.

## 2. 저장소와 관계

```text
[코드]   Product (FixedProductRepository, 고정 목록)
            ┆ productId로 참조 (FK 없음)
[Redis]  Cart (cart:{customerId}, JSON, TTL)
            ┆ idempotencyKey로 논리 연결 (FK 없음)

[RDB]    Order 1 --- N OrderLine        ← 구현됨
         Order 1 --- N Payment          ← 온라인 카드 전액 결제 구현됨

Future: Product 1 --- N Item
```

`Product`는 고객에게 판매하는 상품 카탈로그 단위이고, `Item`은 매입가·매입 거래처·재고를 관리하는 품목 단위다. 하나의 `Product`에 여러 `Item`이 연결될 수 있다. 주문은 `Item`이 아니라 판매 시점의 `Product`를 참조하는 `OrderLine`을 가진다.

### 테이블 명명

`order`는 SQL 예약어이므로 주문 테이블은 `orders`로 고정한다. 엔티티 클래스 이름은 `Order`를 유지하고 `@Table(name = "orders")`로 매핑한다. 나머지 테이블은 `order_lines`, `payments`로 쓴다.

## 3. 상품과 장바구니

### 3.1 Product (Mock)

| 필드 | 설명 | 제약 |
| --- | --- | --- |
| `id` | 상품 식별자 | 카탈로그 안에서 유일 |
| `name` | 판매명 | 필수 |
| `price` | 판매가(KRW) | 0 이상 |

저장소가 없다. 목록은 [상품 조회 API 명세](specs/product-api.md#3-mock-상품-목록)를 따른다.

### 3.2 Cart (Redis)

- 키: `cart:{customerId}`
- 값: JSON 문자열 하나. `SET ... EX`로 한 번에 쓴다.
- TTL: 설정값 `payment-playground.cart.ttl`(기본 30분). 저장할 때마다 다시 설정하고, 조회는 연장하지 않는다.
- 상품이 하나도 없으면 키가 없다.

| 필드 | 설명 | 제약 |
| --- | --- | --- |
| `customerId` | 고객 식별자 | 필수, 키 이름과 동일 |
| `idempotencyKey` | 체크아웃 멱등키(UUID) | 필수, 장바구니가 처음 저장될 때 발급, 이후 변경 불가 |
| `lines` | `{ productId, quantity }` 배열 | 비어 있지 않음, `productId` 중복 없음, 수량 1–99 |
| `createdAt` | 첫 저장 시각 | 필수 |
| `updatedAt` | 마지막 저장 시각 | 필수 |

상품명·판매가·합계는 저장하지 않는다. 응답할 때 카탈로그로 계산한다. `expiresAt`도 저장하지 않고 Redis TTL로 계산한다. 결제 정보는 어떤 형태로도 저장하지 않는다.

Cart 생명주기:

1. 상품이 있는 첫 `POST /cart`에서 키가 생기고 멱등키가 발급된다.
2. 이후 `POST /cart`마다 `lines`·`updatedAt`이 교체되고 TTL이 다시 설정된다. 멱등키와 `createdAt`은 유지된다.
3. 빈 목록 저장이나 TTL 만료로 키가 사라지면 멱등키도 사라진다.
4. 주문 커밋 후 장바구니를 삭제한다. 체크아웃 키는 주문에 남는다([ADR-0007](adr/0007-checkout-idempotency-key.md)).

> 4·5장은 [주문 API](specs/order-api.md#3-저장-모델) 기준이다. 현재 주문은 `CREATED`로 생성된다. `PAID` 전이와 7장의 `payments`는 [결제 API](specs/payment-api.md)를 따른다. 8·9장은 이후 수단별 확장에 참고한다.

## 4. Order (`orders`)

| 필드 | 설명 | 제약 |
| --- | --- | --- |
| `id` | 주문 식별자(UUID) | PK |
| `idempotencyKey` | 원본 Cart의 멱등키 | unique, 필수 |
| `customerId` | 고객 참조 식별자 | 필수 |
| `status` | `CREATED`, `PAID` | 필수, 대문자만 허용 |
| `totalAmount` | 주문 총액 | 0 이상(`CHECK (total_amount >= 0)`) |
| `createdAt` | 주문 생성 시각 | 필수 |
| `updatedAt` | 마지막 상태 변경 시각 | 필수 |

정합성 규칙: `totalAmount = Σ(OrderLine.quantity × OrderLine.unitPrice)`.

`POST /orders`는 Order·OrderLine 생성을 하나의 DB 트랜잭션에서 수행하고, 커밋 후 Redis Cart를 삭제한다. `idempotencyKey`의 unique 제약으로 하나의 키가 여러 주문을 만들지 못하게 한다.

상태:

- `CREATED`: 결제 가능. `FAILED` 결제가 있어도 이 상태를 유지한다.
- `PAID`: `APPROVED` 결제가 하나 있다. 새 결제 불가.

## 5. OrderLine (`order_lines`)

| 필드 | 설명 | 제약 |
| --- | --- | --- |
| `id` | 주문 라인 식별자(UUID) | PK |
| `orderId` | 소속 주문 식별자 | FK, 필수, `(orderId, productId)` unique |
| `productId` | 상품 참조 식별자 | 필수 |
| `productName` | 주문 시점 상품명 스냅샷 | 필수 |
| `quantity` | 수량 | 1–99 |
| `unitPrice` | 주문 시점 단가 | 0 이상 |
| `lineAmount` | `quantity × unitPrice` | 서버 계산, `CHECK (line_amount = unit_price * quantity)` |

저장 방식(`db/migration/{mysql,postgresql}/`의 V1·V2 기준, [ADR-0008](adr/0008-mysql-and-postgresql-instead-of-sqlite.md)). 두 DB의 마이그레이션은 이 문서의 필드·제약을 같은 의미로 구현한다.

| 의미 | MySQL | PostgreSQL |
| --- | --- | --- |
| 주문·주문 라인 `id`(Hibernate가 만드는 UUID) | `binary(16)` | `uuid` |
| 시각(`createdAt`, `updatedAt`) | `datetime(6)`, UTC | `timestamptz` |
| 금액 / 수량 | `bigint` / `int` | `bigint` / `integer` |
| 문자열 | `varchar(n)`(멱등키는 `utf8mb4_bin`) | `text` |

- API의 `orderId`는 UUID의 문자열 표현이다.
- 주문 생성 시각은 마이크로초로 잘라 저장해, 처음 응답과 이후 조회의 `createdAt`이 같다.
- `order_lines.order_id`는 `orders.id`를 참조하는 FK이며, FK와 `CHECK`는 두 DB 모두 강제한다.

`OrderLine`은 주문 후 변경하지 않는다. `itemId`는 이 MVP에 추가하지 않는다. 하나의 상품을 어떤 품목에서 출고·매입했는지는 재고/조달 기능과 함께 별도 할당 모델로 추가한다.

## 6. 향후 Product와 Item 모델

| 엔티티 | 책임 | 핵심 관계 |
| --- | --- | --- |
| `Product` | 고객 판매명, 판매가, 노출 상태를 관리하는 상품 | `Product 1 : N Item` |
| `Item` | 매입 거래처, 매입가, 공급사 SKU, 재고 관리 단위 | 하나의 `Product`에 귀속 |
| `OrderLine` | 주문 시점의 `Product`·수량·판매가 스냅샷 | `Order 1 : N OrderLine` |

`Item`은 주문 라인을 의미하지 않으며, `OrderItem`이라는 클래스·테이블·API 이름을 만들지 않는다.

## 7. Payment (`payments`)

> MySQL과 PostgreSQL에 각각 `V3__create_payments.sql`로 결제 테이블을 만들고 `V4__reject_blank_payment_details.sql`로 공백 검사를 강화한다.

결제 한 행은 PG의 결과가 확정된 한 번의 시도다. 주문 한 건에 거절 여러 건과 승인 최대 한 건을 허용한다. 체크아웃 키와 고객은 `orders`를 통해 확인한다. 결제에 키를 복사하지 않는다. 여러 시도를 기록할 수 있도록 `order_id`에 단독 UNIQUE를 걸지 않는다.

| 열 | 저장 값 | 제약 |
| --- | --- | --- |
| `id` | 결제 ID, UUID | PK |
| `order_id` | 주문 ID, UUID | NOT NULL, FK → `orders.id`, 조회 인덱스 |
| `method` | `ONLINE_CARD` | NOT NULL, 허용값 CHECK |
| `status` | `APPROVED`, `FAILED` | NOT NULL, 허용값 CHECK |
| `amount` | 승인 요청 금액, KRW 정수 | NOT NULL, 0 이상, 주문 총액과 일치 |
| `provider_transaction_id` | PG 승인 거래 ID, 문자열 | 승인 시 필수, 수단별 유일 |
| `approved_at` | PG 승인 시각 | 승인 시 필수 |
| `failure_code` | 표준화한 거절 코드 | 거절 시 필수 |
| `failure_message` | 허용한 고정 거절 문구 | 거절 시 필수 |
| `created_at` | 시도 결과 저장 시각 | NOT NULL |

- UUID·금액·시각은 5장과 같은 타입을 쓴다. 시각은 UTC 마이크로초까지 저장한다. MySQL 문자열 길이는 수단·상태 20자, 거래 ID·거절 코드 64자, 거절 문구 255자다. PostgreSQL은 `text`를 쓴다.
- DB가 `CHECK`로 결과 조합을 검증한다. `APPROVED`는 거래 ID·승인 시각이 있고 거절 두 필드가 모두 NULL이다. `FAILED`는 거절 두 필드가 있고 승인 두 필드가 모두 NULL이다. 필수 문자열은 비어 있거나 스페이스·탭·줄바꿈 등 공백 문자로만 구성될 수 없다.
- MySQL의 수단·상태·거래 ID는 대소문자를 구분한다. `UNIQUE (method, provider_transaction_id)`는 같은 거래 ID의 중복 저장을 막는다. 거절 시 거래 ID는 NULL이므로 여러 거절을 남길 수 있다.
- 서비스는 기존 승인 반환이나 PG 호출에 앞서 요청의 `amount`와 주문의 `totalAmount`를 대조한다. 다르면 결제 행을 만들지 않는다. 일치하면 주문 총액을 승인 및 저장 금액으로 사용한다. 승인 저장과 주문의 `CREATED → PAID` 변경은 같은 트랜잭션에 참여한다. PG의 명시적 거절은 주문의 상태·시각을 바꾸지 않는다.
- 결과 행은 수정하지 않는다. 검증 실패나 PG 결과 불명은 `FAILED`로 저장하지 않는다. 이번 단계에서는 `updated_at`, 카드 승인번호, `metadata`, PG 토큰을 저장하지 않는다.

## 8. 결제수단별 데이터 매핑 (확장 후보)

아래 항목은 향후 각 수단을 연동할 때 검토한다. 이번 마이그레이션의 대상은 7장의 열로 한정한다.

### 8.1 온라인 카드

| 요청/결과 | 저장 위치 | 보존 정책 |
| --- | --- | --- |
| 결제 토큰 | 저장하지 않음 | Gateway 호출 후 폐기, 로그 금지 |
| PG 거래 식별자 | `providerTransactionId` | 저장 |
| 승인번호 | `approvalNumber` | PG가 제공할 때 저장 |
| 승인 시각/금액 | `approvedAt`, `amount` | 저장 |

### 8.2 오프라인 카드 / VAN

제공된 VAN 응답 모델에서 다음 값만 승인 저장 대상으로 삼는다.

| VAN 응답 값 | 대상 필드 | 비고 |
| --- | --- | --- |
| `transaction_number` 또는 `id` | `providerTransactionId` | VAN 거래 고유 식별자 |
| `accept_number` | `approvalNumber` | 승인번호 |
| `accept_date` | `approvedAt` | 파싱 가능해야 함 |
| `response_code` | `metadata.responseCode` | 성공 여부 검증에 사용 |
| `price`, `vat` | `amount`, `metadata.vatAmount` | 주문 금액과 대조 |
| `issuer_code`, `acquirer_code` | `metadata` | 카드사 코드 |
| `cat_id`, `device_number` | `metadata` | 단말 추적용 |
| 마스킹된 카드 식별값 | `metadata.maskedCardNumber` | 이미 마스킹된 값만 허용 |

다음 필드는 저장 및 로그 금지다: `track2`, `person_number`, `pin`, 원 카드번호, OTC/OTC2, XID, ECI, CAVV, 서명 데이터, 원본 전문 바이트.

`VANApproveResponse`는 현장 단말/연동 계층의 파싱 참조로만 사용한다. API·도메인 계층에는 이를 직접 노출하지 않고 `OfflineCardApprovalCommand`로 필요한 값만 변환한다.

### 8.3 자체 포인트

| 요청/결과 | 저장 위치 | 보존 정책 |
| --- | --- | --- |
| 바코드 원문 | 저장하지 않음 | 승인 후 폐기, 로그 금지 |
| 등록 결제수단 식별자 | 저장하지 않음 | 이 MVP에서는 요청 처리 후 폐기 |
| 포인트 거래 식별자 | `providerTransactionId` | 저장 |
| 차감 금액·승인 시각 | `amount`, `approvedAt` | 저장 |
| 채널(`ONLINE`/`OFFLINE`) | `metadata.channel` | 저장 가능 |

## 9. metadata 정책 (확장 후보)

`metadata`는 JSON 문자열로 저장하며, 검색·정합성의 핵심이 아닌 비민감 부가 정보만 담는다.

```json
{
  "responseCode": "0000",
  "vatAmount": 1364,
  "issuerCode": "01",
  "acquirerCode": "01",
  "terminalId": "CAT-001",
  "maskedCardNumber": "1234-****-****-5678"
}
```

`metadata`에도 API 요청/응답 원문 전체, VAN 원본 전문·바이너리·서명 데이터, 카드번호·Track2·PIN·주민번호·카드 인증 원문, 온라인 PG 토큰, 포인트 바코드 원문을 넣지 않는다.

## 10. 인덱스와 무결성

- unique 제약: `orders.idempotency_key`, `(payments.method, payments.provider_transaction_id)`.
- 조회 인덱스: `order_lines.order_id`, `payments.order_id`.
- FK: `order_lines.order_id → orders.id`, `payments.order_id → orders.id`(DB가 강제). 주문과 라인은 한 트랜잭션에서 함께 저장한다.
- 금액과 수량은 애플리케이션 검증과 DB 제약(`CHECK`)을 함께 적용한다. 제약은 Flyway 마이그레이션 SQL에 정의한다.
- "주문당 `APPROVED` 결제는 최대 하나"는 이 단계에서 애플리케이션 검사로만 보장한다. 동시 요청에서는 깨질 수 있다([PRD 8. 알려진 한계](prd.md#8-알려진-한계)).
