-- V3의 TRIM 검사에서 통과하던 탭·줄바꿈만 있는 결과 값도 거절한다.
ALTER TABLE payments ADD CONSTRAINT chk_payments_nonblank_details CHECK (
	(provider_transaction_id IS NULL OR provider_transaction_id REGEXP '[^[:space:]]')
	AND (failure_code IS NULL OR failure_code REGEXP '[^[:space:]]')
	AND (failure_message IS NULL OR failure_message REGEXP '[^[:space:]]')
);
