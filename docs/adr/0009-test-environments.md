# ADR-0009: 테스트 환경을 단위·통합, E2E, 성능 측정 세 단계로 나눈다

- 상태: 초안
- 일자: 2026-10-16
- 관계: [ADR-0008](0008-mysql-and-postgresql-instead-of-sqlite.md)의 MySQL·PostgreSQL 두 DB 지원을 전제로 한다. [PRD 8. 알려진 한계](../prd.md#8-알려진-한계)의 "자동 테스트는 실제 Redis를 쓰지 않는다"를 E2E 단계에서 보완한다.

## 맥락

지금 자동 테스트는 Redis 없이 Redis 명령 호출과 인자까지만 확인한다. 실제 직렬화, TTL, 마이그레이션이 빈 DB에 적용되는지는 사람이 `bootRun`과 `curl`로 확인해 왔다. 기능이 늘수록 이 수동 확인이 반복된다.

다음 단계의 성능 측정은 API 서버와 DB의 자원·버전·설정을 고정한 상태에서, 해결책 적용 전후를 같은 조건으로 비교해야 한다.

세 가지 요구가 서로 다르다. 개발 중의 테스트는 빠르고 어디서나 돌아야 하고, E2E는 실제 구성요소로 사용자 흐름을 확인해야 하며, 성능 측정은 환경을 고정하고 부하를 만들어야 한다.

DB가 두 개라서 요구가 하나 더 있다. 마이그레이션 SQL이 두 벌이므로 두 DB 모두에서 같은 테스트가 통과해야 한다. 그런데 PostgreSQL은 Docker 없이 테스트 JVM 안에서 띄울 수 있지만, MySQL은 그런 방법이 사실상 없다. Docker가 없는 환경(원격 작업 환경 등)에서도 개발 중 테스트는 돌아야 한다.

## 결정

| 단계 | 명령 | 대상 | DB·Redis | Docker | `check` 포함 |
| --- | --- | --- | --- | --- | --- |
| 단위·통합 | `./gradlew test` | 도메인, 서비스, 컨트롤러, 저장소 | Embedded PostgreSQL 18.6, Redis는 대체 | 불필요 | 예 |
| 단위·통합(MySQL) | `./gradlew mysqlTest` | `test`와 같은 테스트 | Testcontainers MySQL 8.4, Redis는 대체 | 필요 | 아니오 |
| E2E | `./gradlew e2eTest` | 컨테이너로 띄운 앱에 실제 HTTP 호출 | Compose의 MySQL 8.4와 PostgreSQL 18.6 각각, Redis 7.4 | 필요 | 아니오 |
| 성능 측정 | (성능 스펙에서 정함) | 같은 Compose 환경에 부하 | 위와 같음 | 필요 | 아니오 |

- **단위·통합(`test`):** `io.zonky.test:embedded-postgres`(2.2.2, 바이너리 18.6.0)로 실제 PostgreSQL을 테스트 JVM 안에서 한 번 띄워 모든 `@SpringBootTest`가 공유한다. Docker 없이 맥과 Linux arm64에서 모두 돈다. 개발 중과 구현 계획의 Task마다 돌리는 기본 테스트다.
- **단위·통합(`mysqlTest`):** `test` 소스셋의 테스트를 그대로 한 번 더 돌리는 별도 `Test` 태스크다. 시스템 속성(`test.db=mysql`)으로 테스트용 DB 설정이 Embedded PostgreSQL 대신 Testcontainers MySQL(`mysql:8.4`, 정확한 패치 버전)을 띄운다. 테스트 코드는 따로 쓰지 않는다. DB를 쓰지 않는 테스트도 함께 돌지만 따로 거르지 않는다. PR 전에 맥에서 돌린다.
- **DB별 기대 결과:** 대부분의 테스트는 두 DB에서 같은 결과를 기대한다. 이후 동시성 실험처럼 MVCC 차이로 결과가 달라지는 테스트는 기대 결과를 DB별로 나눠 적고, 테스트가 현재 DB를 확인해 해당 기대 결과로 단언한다. 이 차이가 학습 목표의 관찰 결과가 된다.
- **E2E:** 별도 소스셋 `src/e2eTest`와 Gradle 태스크를 둔다. `e2eTestMysql`과 `e2eTestPostgresql`이 같은 테스트를 각 DB 스택으로 돌리고, `e2eTest`는 둘을 차례로 실행한다. Testcontainers(2.0.5, Spring Boot BOM)의 `ComposeContainer`가 저장소 루트의 Compose 파일을 해당 DB 프로필로 띄우고, 테스트는 HTTP 요청과 Redis·DB 상태를 직접 확인한다. 세부는 [E2E 테스트 명세](../specs/e2e-test.md).
- **`check`와의 관계:** Docker가 필요한 태스크(`mysqlTest`, `e2eTest*`)는 `check`·`build`에 넣지 않아 Docker가 없어도 빌드가 된다.
- **앱 이미지:** `bootJar` 결과를 복사하는 `Dockerfile`로 만든다. JVM 옵션을 이미지 정의에서 고정하기 위해서다.
- **환경 고정:** 이미지 버전(정확한 패치 버전), 컨테이너 자원 상한(`cpus`, `mem_limit`), JVM 힙·GC, Hikari 풀 크기, DB 설정을 Compose 파일에 명시한다. 두 DB에는 같은 자원 상한을 준다. E2E와 성능 측정이 같은 값을 공유한다.
- **성능 측정:** 별도 스펙에서 정한다. 방향은 같은 Compose 환경에 k6 컨테이너로 부하를 주고, 두 DB에서 같은 시나리오를 돌려 비교하는 것이다. 코어 분리(`cpuset`)와 워밍업·반복 측정 규칙은 그 스펙에서 정한다.

## 고려한 대안

### 대안 1: 단위·통합 테스트를 모두 Testcontainers로

- 장점: E2E와 같은 DB 이미지를 쓰고, 두 DB를 한 태스크에서 돌릴 수 있다.
- 단점: `./gradlew test`마다 Docker가 필요하다. Docker 없는 환경에서 테스트를 돌릴 수 없다.

채택하지 않는다. 기본 테스트는 Embedded PostgreSQL로 Docker 없이 돌리고, Docker가 필요한 MySQL 테스트는 `mysqlTest`로 분리한다. Embedded 바이너리 버전은 Compose 이미지와 같은 18.6으로 맞춘다.

### 대안 2: MySQL 대신 MariaDB4j로 Docker 없이 테스트

- 장점: Docker 없이 MySQL 계열 DB를 테스트 JVM에서 띄운다.
- 단점: MariaDB는 MySQL과 갈라진 지 오래되어 InnoDB 구현, 잠금, SQL 방언에 차이가 있다. MySQL의 MVCC 동작을 확인하려는 목적에 맞지 않는다.

채택하지 않는다.

### 대안 3: H2 호환 모드

- 장점: 가장 가볍다.
- 단점: 제약·잠금·SQL 방언이 실제 DB와 달라, DB 제약과 MVCC를 실험하는 이 프로젝트에서는 테스트가 잘못된 확신을 준다.

채택하지 않는다.

### 대안 4: MySQL은 E2E에서만 확인

- 장점: 태스크가 하나 줄어든다.
- 단점: MySQL 마이그레이션 오류가 E2E에서야 앱이 뜨지 않는 형태로 드러나 원인을 찾기 어렵다. 저장소·서비스 수준의 DB별 동작 차이를 확인할 곳이 없다.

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

- `./gradlew test`는 Docker 없이 실제 PostgreSQL로 돈다. 첫 실행에 PostgreSQL 바이너리를 내려받는다.
- PR 전에는 Docker가 실행 중인 맥에서 `./gradlew test mysqlTest e2eTest`를 돌린다. 원격 작업 환경처럼 Docker가 없는 곳에서는 `test`까지만 확인할 수 있다.
- 실제 Redis 직렬화·TTL과 빈 DB에 대한 두 DB 마이그레이션 적용을 E2E가 자동으로 확인한다. PRD의 해당 알려진 한계가 줄어든다.
- 후속 과제: GitHub Actions 러너에는 Docker가 있으므로, PR마다 `mysqlTest`와 `e2eTest`를 자동으로 돌리는 워크플로를 붙일 수 있다.
- 성능 측정 스펙은 Compose 환경을 그대로 가져다 쓴다.
