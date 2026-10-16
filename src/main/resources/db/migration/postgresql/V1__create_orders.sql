-- 의미는 db/migration/mysql/V1__create_orders.sql과 같다(ADR-0008).

CREATE TABLE orders (
	id              uuid        PRIMARY KEY,
	idempotency_key text        NOT NULL UNIQUE,
	customer_id     text        NOT NULL,
	status          text        NOT NULL CHECK (status IN ('CREATED', 'PAID')),
	total_amount    bigint      NOT NULL CHECK (total_amount >= 0),
	created_at      timestamptz NOT NULL,
	updated_at      timestamptz NOT NULL
);

CREATE TABLE order_lines (
	id           uuid    PRIMARY KEY,
	order_id     uuid    NOT NULL REFERENCES orders (id),
	product_id   text    NOT NULL,
	product_name text    NOT NULL,
	unit_price   bigint  NOT NULL CHECK (unit_price >= 0),
	quantity     integer NOT NULL CHECK (quantity BETWEEN 1 AND 99),
	line_amount  bigint  NOT NULL,
	CONSTRAINT chk_order_lines_line_amount CHECK (line_amount = unit_price * quantity),
	UNIQUE (order_id, product_id)
);
