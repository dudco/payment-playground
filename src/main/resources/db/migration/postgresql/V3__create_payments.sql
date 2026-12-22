CREATE TABLE payments (
	id                      uuid NOT NULL PRIMARY KEY,
	order_id                uuid NOT NULL,
	method                  text NOT NULL CHECK (method = 'ONLINE_CARD'),
	status                  text NOT NULL CHECK (status IN ('APPROVED', 'FAILED')),
	amount                  BIGINT NOT NULL CHECK (amount >= 0),
	provider_transaction_id text,
	approved_at             timestamptz,
	failure_code            text,
	failure_message         text,
	created_at              timestamptz NOT NULL,
	FOREIGN KEY (order_id) REFERENCES orders (id),
	UNIQUE (method, provider_transaction_id),
	CONSTRAINT chk_payments_result CHECK (
		(status = 'APPROVED'
			AND provider_transaction_id IS NOT NULL AND TRIM(provider_transaction_id) <> ''
			AND approved_at IS NOT NULL AND failure_code IS NULL AND failure_message IS NULL)
		OR
		(status = 'FAILED'
			AND provider_transaction_id IS NULL AND approved_at IS NULL
			AND failure_code IS NOT NULL AND TRIM(failure_code) <> ''
			AND failure_message IS NOT NULL AND TRIM(failure_message) <> '')
	)
);

CREATE INDEX idx_payments_order_id ON payments (order_id);
