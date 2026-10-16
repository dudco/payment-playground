# ADR-0009: 테스트를 단위 테스트와 E2E 두 단계로 시작하고, DB 통합 테스트는 동시성 단계에서 추가한다

- 상태: 초안
- 일자: 2026-10-16
- 관계: [ADR-0008](0008-mysql-and-postgresql-instead-of-sqlite.md)의 MySQL·PostgreSQL 두 DB 지원을 전제로 한다. [PRD 8. 알려진 한계](../prd.md#8-알려진-한계)의 "자동 테스트는 실제 Redis를 쓰지 않는다"를 E2E 단계에서 보완한다.

## 맥락

지금 자동 테스트는 Redis 없이 Redis 명령 호출과 인자까지만 확인하지만, 주문 테스트는 `@SpringBootTest`로 SQLite를 실제로 띄운다. 실제 Redis 직렬화·TTL과 마이그레이션 적용은 사람이 `bootRun`과 `curl`로 확인해 왔다.

DB가 MySQL·PostgreSQL 두 개가 되면서([ADR-0008](0008-mysql-and-postgresql-instead-of-sqlite.md)), 단위 테스트에서 실제 DB를 띄우는 비용이 커졌다. PostgreSQL은 Docker 없이 테스트 JVM 안에서 띄울 수 있지만 MySQL은 그런 방법이 사실상 없어, 두 DB를 단위 테스트에서 다루려면 DB 실행 방식이 두 가지가 되거나 모든 테스트에 Docker가 필요하다.

한편 실제 DB가 있어야만 확인되는 것을 나눠 보면 다음과 같다.

| 확인할 것 | 지금 필요한가 | 확인할 곳 |
| --- | --- | --- |
| 마이그레이션 실행, 엔티티 매핑(`ddl-auto=validate`) | 필요 | 앱이 뜨는 것 자체 → E2E |
| 시각 마이크로초 저장, 지연 로딩, 저장 후 재조회 | 필요 | 저장소를 넘나드는 사용자 흐름 → E2E |
| unique·`CHECK`·FK 제약 | 필요 | DB에 직접 쓰는 확인 → E2E 하네스의 JDBC |
| 트랜잭션 순서를 제어하는 동시성·MVCC 실험 | 아직 없음 | HTTP로는 순서를 제어할 수 없어 E2E에 맞지 않음 → 이후 DB 통합 테스트 |

지금 주문 기능에는 마지막 줄에 해당하는 테스트가 없다. 같은 키의 동시 주문은 [주문 스펙](../specs/order-api.md#7-알려진-한계)에서 이후 단계로 미뤄 두었다.

다음 단계의 성능 측정은 API 서버와 DB의 자원·버전·설정을 고정한 상태에서, 해결책 적용 전후를 같은 조건으로 비교해야 한다.

## 결정

| 단계 | 명령 | 대상 | DB·Redis | Docker | `check` 포함 | 도입 |
| --- | --- | --- | --- | --- | --- | --- |
| 단위 | `./gradlew test` | 도메인, 서비스, 컨트롤러, 저장소 | 쓰지 않음(대체) | 불필요 | 예 | 지금 |
| E2E | `./gradlew e2eTest` | 컨테이너로 띄운 앱에 실제 HTTP 호출, 마이그레이션 제약 | Compose의 MySQL 8.4와 PostgreSQL 18.6 각각, Redis 7.4 | 필요 | 아니오 | 지금 |
| DB 통합 | `./gradlew integrationTest` | 실제 트랜잭션·잠금·MVCC 동작 | Testcontainers로 두 DB(필요하면 Redis) | 필요 | 아니오 | 동시성 단계 |
| 성능 측정 | (성능 스펙에서 정함) | 같은 Compose 환경에 부하 | E2E와 같음 | 필요 | 아니오 | 성능 단계 |

### 단위 테스트

- 실제 DB와 Redis를 띄우지 않는다. 테스트 대상의 아래 계층을 대체하고, 호출과 인자까지만 확인한다.
  - 서비스: 저장소를 Mockito 목이나 가짜로 대체한다. "주문이 저장된다"는 저장소의 `save`가 기대한 엔티티로 호출되는 것으로, "저장되지 않는다"는 호출되지 않는 것으로 확인한다.
  - 컨트롤러: `@WebMvcTest`로 웹 계층만 띄우고 서비스를 대체한다.
  - 장바구니 저장소: 지금처럼 `StringRedisTemplate`을 대체해 Redis 명령과 인자를 확인한다.
- `@SpringBootTest`로 전체 컨텍스트를 띄우는 테스트를 두지 않는다. 앱 전체가 실제 설정으로 뜨는지는 E2E가 확인한다.
- 지금 SQLite로 도는 주문 테스트(`OrderServiceTest`, `OrderControllerTest`, `OrderPersistenceTest`, `PaymentPlaygroundApplicationTests`)는 이 방식으로 다시 쓰거나, DB가 있어야 하는 확인은 E2E로 옮긴다. 구체적인 대응은 구현 계획에서 정한다.

### E2E

- 별도 소스셋 `src/e2eTest`와 Gradle 태스크를 둔다. `e2eTestMysql`과 `e2eTestPostgresql`이 같은 테스트를 각 DB 스택으로 돌리고, `e2eTest`는 둘을 차례로 실행한다.
- Testcontainers(2.0.5, Spring Boot BOM)의 `ComposeContainer`가 저장소 루트의 Compose 파일을 해당 DB 프로필로 띄운다. 테스트는 HTTP 요청과 Redis·DB 상태를 직접 확인하고, 마이그레이션 제약은 JDBC로 DB에 직접 써서 확인한다. 세부는 [E2E 테스트 명세](../specs/e2e-test.md).
- 단위 테스트가 대체한 것(실제 DB·Redis와 앱 조립)만 확인한다. 기능별 세부 규칙은 단위 테스트가 확인한다.

### DB 통합 테스트(동시성 단계에서 도입)

- 방향만 정해 둔다. 별도 소스셋 `src/integrationTest`에서 Testcontainers로 두 DB를 띄우고, 같은 테스트를 DB별 태스크로 돌린다. 앱의 저장소·서비스를 직접 호출해 트랜잭션 순서를 코드로 제어한다.
- MVCC 차이로 결과가 DB마다 다른 테스트는 기대 결과를 DB별로 나눠 적는다. 이 차이가 [ADR-0008](0008-mysql-and-postgresql-instead-of-sqlite.md)의 학습 목표의 관찰 결과가 된다.
- 세부(소스셋 구성, 컨테이너 공유, DB 정리 방식)는 동시성 단계의 스펙에서 정한다. 그때 E2E의 제약 확인을 이 단계로 옮길지도 함께 정한다.

### 환경 고정과 공통

- **`check`와의 관계:** Docker가 필요한 태스크는 `check`·`build`에 넣지 않아 Docker가 없어도 빌드가 된다.
- **앱 이미지:** `bootJar` 결과를 복사하는 `Dockerfile`로 만든다. JVM 옵션을 이미지 정의에서 고정하기 위해서다.
- **환경 고정:** 이미지 버전(정확한 패치 버전), 컨테이너 자원 상한(`cpus`, `mem_limit`), JVM 힙·GC, Hikari 풀 크기, DB 설정을 Compose 파일에 명시한다. 두 DB에는 같은 자원 상한을 준다. E2E와 성능 측정이 같은 값을 공유한다.
- **성능 측정:** 별도 스펙에서 정한다. 방향은 같은 Compose 환경에 k6 컨테이너로 부하를 주고, 두 DB에서 같은 시나리오를 돌려 비교하는 것이다. 코어 분리(`cpuset`)와 워밍업·반복 측정 규칙은 그 스펙에서 정한다.

## 고려한 대안

### 대안 1: 단위 테스트에 Embedded PostgreSQL, MySQL은 별도 태스크(`mysqlTest`)

- 장점: DB 매핑 오류를 `./gradlew test`에서 바로 안다. Docker 없는 환경에서도 PostgreSQL까지는 확인한다.
- 단점: 단위 테스트가 DB를 띄워 느려지고, PostgreSQL을 띄우는 방식이 E2E(컨테이너)와 다르다. 같은 테스트를 두 번 돌리는 태스크가 하나 더 생긴다. 지금 확인할 DB 동작은 E2E로 충분하다.

채택하지 않는다. 이 ADR의 앞선 초안이 이 안이었다.

### 대안 2: 지금부터 단위 → DB 통합 → E2E 세 단계

- 장점: 동시성 실험이 들어갈 자리가 처음부터 있고, 실제 Redis·DB 확인을 E2E보다 빠른 피드백으로 받는다. E2E가 더 짧아진다.
- 단점: 지금은 DB 통합 단계에서만 확인할 것이 없어, 소스셋·태스크·컨테이너 설정을 미리 만드는 비용만 생긴다.

채택하지 않는다. 동시성 단계에서 도입해도 늦지 않다.

### 대안 3: 단위 테스트에 H2 호환 모드

- 장점: 가장 가볍다.
- 단점: 제약·잠금·SQL 방언이 실제 DB와 달라, DB 제약과 MVCC를 실험하는 이 프로젝트에서는 테스트가 잘못된 확신을 준다.

채택하지 않는다.

### 대안 4: MySQL을 MariaDB4j로 Docker 없이 테스트

- 장점: Docker 없이 MySQL 계열 DB를 테스트 JVM에서 띄운다.
- 단점: MariaDB는 MySQL과 InnoDB 구현, 잠금, SQL 방언에 차이가 있어 MySQL의 MVCC 동작을 확인하려는 목적에 맞지 않는다.

채택하지 않는다.

### 대안 5: `bootRun` + 셸 스크립트(`curl`, `jq`) E2E

- 장점: 수동 확인 스크립트를 거의 그대로 쓴다.
- 단점: 단언이 약하고 실패 원인을 찾기 어렵다. 실행 전후 환경 정리를 스크립트가 따로 책임져야 한다. 앱이 호스트에서 돌아 자원 상한을 걸 수 없다.

채택하지 않는다.

### 대안 6: E2E도 k6로 작성

- 장점: E2E 시나리오를 부하 시나리오로 그대로 재사용한다.
- 단점: Redis·DB 상태 확인 같은 정확성 단언에 맞지 않는다. 정확성 테스트와 부하 테스트는 실패 조건이 다르다.

채택하지 않는다. 시나리오 흐름은 성능 스펙에서 k6로 다시 쓴다.

### 대안 7: Spring Boot Docker Compose 지원(`spring-boot-docker-compose`)

- 장점: `bootRun`이 Compose 서비스를 자동으로 띄운다.
- 단점: 앱이 컨테이너 밖에서 돌아 E2E·성능 측정의 앱 자원을 고정할 수 없다.

채택하지 않는다.

### 대안 8: 앱 이미지를 `bootBuildImage`(Buildpacks)로 생성

- 장점: Dockerfile이 필요 없다.
- 단점: 빌드가 느리고, Buildpacks의 메모리 계산기가 JVM 옵션을 정해 측정 조건을 직접 통제하기 어렵다.

채택하지 않는다.

## 결과

- `./gradlew test`는 DB·Redis·Docker 없이 빠르게 돈다. 원격 작업 환경에서도 그대로 돌릴 수 있다.
- 실제 DB·Redis가 관여하는 확인은 모두 E2E에 있어 Docker가 실행 중인 맥에서만 돈다. PR 전에는 `./gradlew test e2eTest`를 돌린다.
- DB 매핑·마이그레이션 실수는 E2E에서 앱이 뜨지 않는 형태로 드러난다. 피드백이 단위 테스트보다 느리므로, 실패 시 앱 컨테이너 로그를 남기는 것을 E2E 하네스의 요구사항으로 둔다.
- 실제 Redis 직렬화·TTL과 빈 DB에 대한 두 DB 마이그레이션 적용을 E2E가 자동으로 확인한다. PRD의 해당 알려진 한계가 줄어든다.
- 동시성 단계에서 DB 통합 테스트를 추가하는 ADR(또는 이 ADR의 갱신)이 필요하다.
- 후속 과제: GitHub Actions 러너에는 Docker가 있으므로, PR마다 `e2eTest`를 자동으로 돌리는 워크플로를 붙일 수 있다.
