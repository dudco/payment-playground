# ADR-0008: 주문·결제 RDB를 SQLite에서 PostgreSQL로 전환

- 상태: 초안
- 일자: 2026-10-16
- 관계: [ADR-0004](0004-flyway-schema-migration.md)의 "Flyway SQL 마이그레이션으로만 스키마를 바꾼다"는 유지하고, SQLite 전제(맥락, `flyway-core`만으로 SQLite 지원)를 대체한다. 테스트 환경은 [ADR-0009](0009-test-environments.md)에서 정한다.

## 맥락

이 프로젝트의 다음 단계는 같은 키의 동시 주문, 중복 결제 같은 동시성·정합성 문제를 재현하고 해결하는 것이다. SQLite는 DB 파일 하나에 쓰기 잠금을 하나만 둔다. 동시 쓰기는 행 단위 경합이 일어나기 전에 파일 잠금(`SQLITE_BUSY`)에서 막힌다. 그래서 행 잠금, 격리 수준, `SELECT ... FOR UPDATE`처럼 실제 서비스에서 마주칠 문제를 재현할 수 없고, 측정 결과도 실제 서비스와 다른 이유로 나빠진다.

SQLite에 맞추느라 생긴 우회도 있다. 시각 타입이 없어 문자열로 저장했고(`InstantTextConverter`), 엔티티 열마다 `columnDefinition`을 적어 스키마 검증을 맞췄으며, FK를 강제하지 않았다. `CHECK`를 바꾸려면 테이블을 다시 만들어야 해서 결제용 상태 값(`PAID`)을 미리 허용해 두기도 했다.

아직 공유된 운영 데이터는 없다. 주문 테이블은 각자의 로컬 SQLite 파일에만 있다.

## 결정

- 주문·결제 RDB는 PostgreSQL 18(`18.6`)을 쓴다. 로컬 개발·E2E·성능 측정 모두 같은 버전을 쓴다([ADR-0009](0009-test-environments.md)).
- 의존성: `org.postgresql:postgresql`(런타임), `org.flywaydb:flyway-database-postgresql`을 추가하고 `org.xerial:sqlite-jdbc`, `org.hibernate.orm:hibernate-community-dialects`를 제거한다. 버전은 Spring Boot BOM을 따른다.
- 접속 정보는 환경 변수로 받는다. 기본값은 로컬 Docker Compose의 PostgreSQL이다.
- **마이그레이션 기준선 재설정:** `V1__create_orders.sql`을 PostgreSQL용으로 새로 쓴다. 이미 main에 들어간 마이그레이션을 고치는 것은 [ADR-0004](0004-flyway-schema-migration.md)의 "적용된 파일은 수정하지 않는다"에 대한 한 번의 예외다. DB 자체가 바뀌어 기존 이력이 이어지지 않고, 이 파일을 적용한 DB는 버릴 로컬 SQLite 파일뿐이기 때문이다. 이 ADR 이후로는 다시 ADR-0004 규칙을 따른다.
- 타입은 PostgreSQL 기본 타입을 쓴다.
  - 주문·주문 라인 ID: `uuid`(엔티티는 `java.util.UUID`). API의 `orderId`는 지금처럼 문자열이다.
  - 시각: `timestamptz`. `Instant`를 그대로 매핑하고 `InstantTextConverter`는 지운다. PostgreSQL 정밀도가 마이크로초이므로 주문 생성 시각은 마이크로초로 잘라 저장한다(처음 응답과 재요청 응답의 `createdAt`이 같아야 하기 때문).
  - 금액: `bigint`, 수량: `integer`, 문자열: `text`.
  - `columnDefinition`은 지우고 Hibernate `PostgreSQLDialect`의 기본 매핑을 쓴다.
- FK `order_lines.order_id → orders.id`를 강제한다.
- 테스트 DB 정리는 Flyway 이력을 뺀 모든 테이블을 한 번의 `TRUNCATE ... CASCADE`로 비운다.
- 로컬 SQLite 파일과 `data/` 디렉터리, 관련 `.gitignore` 항목을 지운다.

## 고려한 대안

### 대안 1: SQLite 유지

- 장점: 설치할 것이 없고 파일 하나로 끝난다.
- 단점: 동시 쓰기가 파일 잠금 하나로 직렬화되어, 프로젝트가 실험하려는 행 단위 동시성 문제를 재현할 수 없다.

채택하지 않는다.

### 대안 2: MySQL 8

- 장점: 국내 서비스에서 널리 쓰이고 행 잠금·격리 수준 실험도 가능하다.
- 단점: 트랜잭션 안의 DDL을 지원하지 않아 Flyway 마이그레이션이 중간에 실패하면 스키마가 반쯤 바뀐 채 남는다. 이후 실험할 `SKIP LOCKED`, advisory lock, 부분 인덱스 같은 기능은 PostgreSQL 쪽이 더 풍부하다.

채택하지 않는다.

### 대안 3: PostgreSQL로 바꾸되 V1을 두고 V2로 변환

- 장점: ADR-0004 규칙을 예외 없이 지킨다.
- 단점: SQLite용 V1은 PostgreSQL에서 그대로 실행되지 않는다(`TEXT` 기본 키·시각 등은 실행되더라도 목표 타입과 다르다). V2가 V1을 되돌리는 마이그레이션이 되어 이력만 복잡해진다.

채택하지 않는다.

## 결과

- 로컬에서 앱을 띄우려면 PostgreSQL이 필요하다. `docker compose up -d postgres redis` 후 `./gradlew bootRun`으로 띄운다.
- 동시성 단계에서 행 잠금·격리 수준·제약 위반을 실제 DB 동작으로 재현할 수 있다.
- 각자 가진 로컬 SQLite DB의 주문 데이터는 옮기지 않고 버린다.
- 이 전환 커밋 이후 마이그레이션은 다시 버전을 올려서만 바꾼다.
