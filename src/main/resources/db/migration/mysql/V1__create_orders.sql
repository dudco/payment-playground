-- MySQL은 DDL마다 암묵적으로 커밋하므로 이 파일은 주문 테이블 생성이라는 변경 하나만 담는다(ADR-0008).
-- 두 번째 CREATE에서 실패하면 orders만 남으므로, orders를 지운 뒤 flyway repair로 이력을 고친다.
-- 의미는 db/migration/postgresql/V1__create_orders.sql과 같다.

CREATE TABLE orders (
	id              BINARY(16)   NOT NULL PRIMARY KEY,
	-- 기본 정렬(utf8mb4_0900_ai_ci)은 대소문자를 구분하지 않으므로 멱등키는 바이너리 정렬로 비교한다.
	idempotency_key VARCHAR(255) COLLATE utf8mb4_bin NOT NULL UNIQUE,
	customer_id     VARCHAR(255) NOT NULL,
	status          VARCHAR(20)  NOT NULL CHECK (status IN ('CREATED', 'PAID')),
	total_amount    BIGINT       NOT NULL CHECK (total_amount >= 0),
	created_at      DATETIME(6)  NOT NULL,
	updated_at      DATETIME(6)  NOT NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE order_lines (
	id           BINARY(16)   NOT NULL PRIMARY KEY,
	order_id     BINARY(16)   NOT NULL,
	product_id   VARCHAR(255) NOT NULL,
	product_name VARCHAR(255) NOT NULL,
	unit_price   BIGINT       NOT NULL CHECK (unit_price >= 0),
	quantity     INT          NOT NULL CHECK (quantity BETWEEN 1 AND 99),
	line_amount  BIGINT       NOT NULL,
	-- 다른 열을 참조하는 CHECK는 MySQL에서 열 제약으로 둘 수 없어(ER 3813) 테이블 제약으로 둔다.
	CONSTRAINT chk_order_lines_line_amount CHECK (line_amount = unit_price * quantity),
	UNIQUE (order_id, product_id),
	FOREIGN KEY (order_id) REFERENCES orders (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
