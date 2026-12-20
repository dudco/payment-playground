-- 기본 정렬은 소문자도 허용하므로 상태는 대소문자를 구분해 검사한다.
ALTER TABLE orders
	DROP CHECK orders_chk_1,
	ADD CONSTRAINT chk_orders_status CHECK (status COLLATE utf8mb4_0900_bin IN ('CREATED', 'PAID'));
