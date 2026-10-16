# ADR-0008: 주문·결제 RDB를 SQLite에서 MySQL·PostgreSQL 두 DB로 전환

- 상태: 초안
- 일자: 2026-10-16
- 관계: [ADR-0004](0004-flyway-schema-migration.md)의 "Flyway SQL 마이그레이션으로만 스키마를 바꾼다"는 유지하고, SQLite 전제(맥락, `flyway-core`만으로 SQLite 지원)를 대체한다. 테스트 환경은 [ADR-0009](0009-test-environments.md)에서 정한다.

## 맥락

이 프로젝트의 다음 단계는 같은 키의 동시 주문, 중복 결제 같은 동시성·정합성 문제를 재현하고 해결하는 것이다. SQLite는 DB 파일 하나에 쓰기 잠금을 하나만 둔다. 동시 쓰기는 행 단위 경합이 일어나기 전에 파일 잠금(`SQLITE_BUSY`)에서 막힌다. 그래서 행 잠금, 격리 수준, `SELECT ... FOR UPDATE`처럼 실제 서비스에서 마주칠 문제를 재현할 수 없고, 측정 결과도 실제 서비스와 다른 이유로 나빠진다.

SQLite에 맞추느라 생긴 우회도 있다. 시각 타입이 없어 문자열로 저장했고(`InstantTextConverter`), 엔티티 열마다 `columnDefinition`을 적어 스키마 검증을 맞췄으며, FK를 강제하지 않았다. `CHECK`를 바꾸려면 테이블을 다시 만들어야 해서 결제용 상태 값(`PAID`)을 미리 허용해 두기도 했다.

이 프로젝트에는 학습 목표도 있다. MySQL(InnoDB)과 PostgreSQL은 MVCC를 구현하는 방식이 근본적으로 달라서, 같은 동시성 시나리오에서 다른 결과를 낸다.

| | MySQL 8.4 (InnoDB) | PostgreSQL 18 |
| --- | --- | --- |
| 옛 버전 보관 | 행을 제자리에서 고치고 이전 값을 undo log에 남긴다. 읽을 때 read view 기준으로 undo를 따라가 옛 버전을 만든다 | 새 버전 튜플을 힙에 추가한다(`xmin`/`xmax`). 옛 튜플은 그대로 남는다 |
| 정리 | purge 스레드가 undo를 지운다 | VACUUM이 죽은 튜플을 치운다 |
| 기본 격리 수준 | REPEATABLE READ | READ COMMITTED |
| 팬텀 방지 | 잠그는 읽기에 next-key lock(레코드 + 간격) | 간격 잠금 없음. 스냅샷과 SERIALIZABLE(SSI) |
| REPEATABLE READ에서 같은 행 동시 수정 | 먼저 커밋한 쪽을 기다렸다가 최신 커밋 값에 갱신한다 | 직렬화 실패 오류(`40001`) |
| 기본 키와 저장 | 기본 키 순서로 정렬된 클러스터드 인덱스 | 힙 + 별도 인덱스 |

한 DB만 쓰면 이 차이를 글로만 알게 된다. 같은 코드와 같은 실험을 두 DB에서 나란히 돌려야 차이를 직접 관찰할 수 있다.

아직 공유된 운영 데이터는 없다. 주문 테이블은 각자의 로컬 SQLite 파일에만 있다.

## 결정

### 두 DB를 같은 수준으로 지원한다

- 주문·결제 RDB로 MySQL 8.4 LTS와 PostgreSQL 18(`18.6`)을 모두 지원한다. 어느 쪽도 "보조"가 아니다. 모든 기능은 두 DB에서 같은 테스트를 통과해야 한다([ADR-0009](0009-test-environments.md)).
- 앱은 접속 URL(`SPRING_DATASOURCE_URL` 등 환경 변수)만 보고 DB를 정한다. Hibernate 방언은 JDBC 메타데이터로 자동 감지하고, 앱 코드에 DB 분기를 두지 않는다.
- `bootRun`의 기본 접속 정보는 로컬 Docker Compose의 MySQL이다. PostgreSQL로 띄우려면 환경 변수로 URL을 바꾼다.
- 의존성: `com.mysql:mysql-connector-j`, `org.postgresql:postgresql`(런타임), `org.flywaydb:flyway-mysql`, `org.flywaydb:flyway-database-postgresql`을 추가하고 `org.xerial:sqlite-jdbc`, `org.hibernate.orm:hibernate-community-dialects`를 제거한다. 버전은 Spring Boot BOM을 따른다.

### 격리 수준은 각 DB의 기본값을 그대로 둔다

- 앱 전역으로 격리 수준을 통일하지 않는다. MySQL은 REPEATABLE READ, PostgreSQL은 READ COMMITTED로 돈다.
- 기본값의 차이 자체가 관찰 대상이기 때문이다. 특정 격리 수준이 필요한 실험은 그 실험에서 `@Transactional(isolation = ...)`으로 명시한다.

### 마이그레이션은 DB별 폴더에 같은 버전으로 둔다

- 위치: `db/migration/mysql/`, `db/migration/postgresql/`. `spring.flyway.locations=classpath:db/migration/{vendor}`로 접속한 DB의 폴더만 적용한다.
- 두 폴더는 같은 버전 번호와 같은 스키마 의미를 가진다. 스키마를 바꿀 때는 두 폴더에 같은 버전 파일을 함께 추가한다. 기준 정의는 [데이터 모델](../data-model.md)이다.
- **마이그레이션 기준선 재설정:** `V1__create_orders.sql`을 두 DB용으로 새로 쓴다. 이미 main에 들어간 마이그레이션을 고치는 것은 [ADR-0004](0004-flyway-schema-migration.md)의 "적용된 파일은 수정하지 않는다"에 대한 한 번의 예외다. DB 자체가 바뀌어 기존 이력이 이어지지 않고, 이 파일을 적용한 DB는 버릴 로컬 SQLite 파일뿐이기 때문이다. 이 ADR 이후로는 다시 ADR-0004 규칙을 따른다.
- MySQL은 DDL을 트랜잭션으로 묶지 않아(DDL마다 암묵적 커밋), 마이그레이션이 중간에 실패하면 앞부분만 적용된 채 남는다. 그래서 MySQL 마이그레이션 파일은 한 가지 변경만 담고, 실패하면 남은 변경을 손으로 되돌린 뒤 `flyway repair`로 이력을 고친다.

### 타입

| 의미 | MySQL | PostgreSQL | 엔티티 |
| --- | --- | --- | --- |
| 주문·주문 라인 ID | `binary(16)` | `uuid` | `java.util.UUID` |
| 시각 | `datetime(6)`, UTC로 저장 | `timestamptz` | `Instant` |
| 금액 | `bigint` | `bigint` | `Long` |
| 수량 | `int` | `integer` | `Int` |
| 식별자 성격 문자열(멱등키, 고객 ID, 상품 ID, 상태) | `varchar(n)` | `text` | `String` |
| 표시용 문자열(상품명) | `varchar(255)` | `text` | `String` |

- API의 `orderId`는 지금처럼 UUID 문자열이다.
- 두 DB 모두 시각 정밀도가 마이크로초이므로 주문 생성 시각은 마이크로초로 잘라 저장한다(처음 응답과 재요청 응답의 `createdAt`이 같아야 하기 때문). `InstantTextConverter`는 지운다.
- MySQL은 접속 시간대를 UTC로 고정한다(`hibernate.jdbc.time_zone=UTC`, 커넥터 `connectionTimeZone=UTC`). `timestamp` 대신 `datetime(6)`을 쓰는 이유는 세션 시간대 변환과 2038년 한계를 피하기 위해서다.
- MySQL은 unique 인덱스를 거는 열에 `text`를 쓸 수 없어 `varchar`를 쓴다. 길이는 구현 계획에서 정한다.
- MySQL 테이블은 `ENGINE=InnoDB`, `utf8mb4`를 명시한다. 기본 정렬(`utf8mb4_0900_ai_ci`)은 대소문자를 구분하지 않으므로, 멱등키 열은 `utf8mb4_bin`으로 두어 PostgreSQL과 같이 대소문자를 구분해 비교한다.
- 엔티티의 `columnDefinition`은 지우고 각 방언의 기본 매핑을 쓴다. 위 표와 Hibernate 기본 매핑이 `ddl-auto=validate`를 통과하는지는 구현 계획에서 확인한다.
- 무작위 UUID(v4) 기본 키는 InnoDB 클러스터드 인덱스에서 무작위 위치 삽입(페이지 분할)을 만든다. 지금은 그대로 두고, 성능 단계의 관찰 대상으로 남긴다.

### 제약과 테스트 정리

- FK `order_lines.order_id → orders.id`와 `CHECK` 제약을 두 DB 모두에서 강제한다(MySQL은 8.0.16부터 `CHECK`를 강제한다).
- 테스트 DB 정리는 Flyway 이력을 뺀 모든 테이블을 비운다. PostgreSQL은 한 번의 `TRUNCATE ... CASCADE`, MySQL은 FK 검사를 잠시 끄고 테이블마다 `TRUNCATE`한다.
- 로컬 SQLite 파일과 `data/` 디렉터리, 관련 `.gitignore` 항목을 지운다.

## 고려한 대안

### 대안 1: SQLite 유지

- 장점: 설치할 것이 없고 파일 하나로 끝난다.
- 단점: 동시 쓰기가 파일 잠금 하나로 직렬화되어, 프로젝트가 실험하려는 행 단위 동시성 문제를 재현할 수 없다.

채택하지 않는다.

### 대안 2: PostgreSQL 하나만

- 장점: 마이그레이션이 한 벌이고, Embedded PostgreSQL로 모든 DB 테스트를 Docker 없이 돌린다.
- 단점: InnoDB의 undo 기반 MVCC, next-key lock, 클러스터드 인덱스를 관찰할 수 없어 학습 목표를 채우지 못한다.

채택하지 않는다. 이 ADR의 첫 초안은 이 안이었다. 그때 MySQL을 기각한 근거 중 "`SKIP LOCKED`·잠금 기능이 부족하다"는 틀렸다. MySQL 8.0부터 `SKIP LOCKED`/`NOWAIT`과 이름 잠금(`GET_LOCK`)을 지원한다. 남는 실제 차이는 트랜잭션 DDL과 부분 인덱스가 없다는 점이다.

### 대안 3: MySQL 하나만

- 장점: 마이그레이션이 한 벌이다.
- 단점: 두 DB 비교가 불가능하다. MySQL은 Docker 없이 쓸 만한 내장 실행 방법이 없어, DB가 들어가는 모든 테스트에 Docker가 필요하다([ADR-0009](0009-test-environments.md) 대안 1).

채택하지 않는다.

### 대안 4: 격리 수준을 READ COMMITTED로 통일

- 장점: 두 DB의 동작이 비슷해져 같은 기대 결과로 테스트를 쓸 수 있다.
- 단점: 운영에서 흔히 보는 기본 설정과 달라지고, 기본값 차이라는 관찰 대상을 지운다.

채택하지 않는다.

### 대안 5: 두 DB로 바꾸되 V1을 두고 V2로 변환

- 장점: ADR-0004 규칙을 예외 없이 지킨다.
- 단점: SQLite용 V1은 두 DB 어디서도 목표 타입으로 실행되지 않는다. V2가 V1을 되돌리는 마이그레이션이 되어 이력만 복잡해진다.

채택하지 않는다.

## 결과

- 로컬에서 앱을 띄우려면 MySQL 또는 PostgreSQL이 필요하다. Compose 프로필로 고른다(예: `docker compose --profile mysql up -d mysql redis` 후 `./gradlew bootRun`). 세부는 [E2E 테스트 명세](../specs/e2e-test.md) 2장.
- 동시성 단계에서 행 잠금·격리 수준·제약 위반을 두 DB의 실제 동작으로 재현하고 비교할 수 있다.
- 마이그레이션 SQL을 두 벌 관리한다. 한쪽만 고치는 실수는 두 DB 테스트([ADR-0009](0009-test-environments.md))가 잡는다.
- 각자 가진 로컬 SQLite DB의 주문 데이터는 옮기지 않고 버린다.
- 이 전환 커밋 이후 마이그레이션은 다시 버전을 올려서만 바꾼다.
