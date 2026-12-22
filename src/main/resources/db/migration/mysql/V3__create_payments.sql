CREATE TABLE payments (
	id                      BINARY(16) NOT NULL PRIMARY KEY,
	order_id                BINARY(16) NOT NULL,
	method                  VARCHAR(20) NOT NULL CHECK (method = 'ONLINE_CARD'),
	status                  VARCHAR(20) NOT NULL CHECK (status IN ('APPROVED', 'FAILED')),
	amount                  BIGINT NOT NULL CHECK (amount >= 0),
	provider_transaction_id VARCHAR(64),
	approved_at             DATETIME(6),
	failure_code            VARCHAR(64),
	failure_message         VARCHAR(255),
	created_at              DATETIME(6) NOT NULL,
	FOREIGN KEY (order_id) REFERENCES orders (id),
	UNIQUE (method, provider_transaction_id),
	INDEX idx_payments_order_id (order_id),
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
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_bin;
