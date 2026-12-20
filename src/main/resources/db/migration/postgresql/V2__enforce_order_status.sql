-- PostgreSQL의 기존 제약은 대소문자를 구분한다. 이름만 MySQL과 맞춘다.
ALTER TABLE orders RENAME CONSTRAINT orders_status_check TO chk_orders_status;
