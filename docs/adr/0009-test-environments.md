# ADR-0009: 테스트 환경을 단위·통합, E2E, 성능 측정 세 단계로 나눈다

- 상태: 초안
- 일자: 2026-10-16
- 관계: [ADR-0008](0008-postgresql-instead-of-sqlite.md)의 PostgreSQL 전환을 전제로 한다. [PRD 8. 알려진 한계](../prd.md#8-알려진-한계)의 "자동 테스트는 실제 Redis를 쓰지 않는다"를 E2E 단계에서 보완한다.

## 맥락

지금 자동 테스트는 Redis 없이 Redis 명령 호출과 인자까지만 확인한다. 실제 직렬화, TTL, 마이그레이션이 빈 DB에 적용되는지는 사람이 `bootRun`과 `curl`로 확인해 왔다. 기능이 늘수록 이 수동 확인이 반복된다.

다음 단계의 성능 측정은 API 서버와 DB의 자원·버전·설정을 고정한 상태에서, 해결책 적용 전후를 같은 조건으로 비교해야 한다.

세 가지 요구가 서로 다르다. 개발 중의 테스트는 빠르고 어디서나 돌아야 하고, E2E는 실제 구성요소로 사용자 흐름을 확인해야 하며, 성능 측정은 환경을 고정하고 부하를 만들어야 한다.

## 결정

| 단계 | 명령 | 대상 | DB·Redis | Docker |
| --- | --- | --- | --- | --- |
| 단위·통합 | `./gradlew test` | 도메인, 서비스, 컨트롤러, 저장소 | Embedded PostgreSQL 18.6, Redis는 지금처럼 대체 | 불필요 |
| E2E | `./gradlew e2eTest` | 컨테이너로 띄운 앱에 실제 HTTP 호출 | Docker Compose의 PostgreSQL 18.6, Redis 7.4 | 필요 |
| 성능 측정 | (성능 스펙에서 정함) | 같은 Compose 환경에 부하 | 위와 같음 | 필요 |

- **단위·통합:** `io.zonky.test:embedded-postgres`(2.2.2, 바이너리 18.6.0)로 실제 PostgreSQL을 테스트 JVM 안에서 한 번 띄워 모든 `@SpringBootTest`가 공유한다. Docker 없이 맥과 Linux arm64에서 모두 돈다.
- **E2E:** 별도 소스셋 `src/e2eTest`와 Gradle 태스크 `e2eTest`를 둔다. Testcontainers(2.0.5, Spring Boot BOM)의 `ComposeContainer`가 저장소 루트의 Compose 파일로 앱·PostgreSQL·Redis를 띄우고, 테스트는 HTTP 요청과 Redis·DB 상태를 직접 확인한다. `check`·`build`에는 넣지 않아 Docker가 없어도 빌드가 된다. 세부는 [E2E 테스트 명세](../specs/e2e-test.md).
- **앱 이미지:** `bootJar` 결과를 복사하는 `Dockerfile`로 만든다. JVM 옵션을 이미지 정의에서 고정하기 위해서다.
- **환경 고정:** 이미지 버전(정확한 패치 버전), 컨테이너 자원 상한(`cpus`, `mem_limit`), JVM 힙·GC, Hikari 풀 크기, PostgreSQL 설정을 Compose 파일에 명시한다. E2E와 성능 측정이 같은 값을 공유한다.
- **성능 측정:** 별도 스펙에서 정한다. 방향은 같은 Compose 환경에 k6 컨테이너로 부하를 주고, 코어 분리(`cpuset`)와 워밍업·반복 측정 규칙을 그 스펙에서 정하는 것이다.

## 고려한 대안

### 대안 1: 단위·통합 테스트도 Testcontainers PostgreSQL

- 장점: E2E와 같은 PostgreSQL 이미지를 쓴다.
- 단점: `./gradlew test`마다 Docker가 필요하다. Docker 없는 환경(원격 작업 환경 등)에서 테스트를 돌릴 수 없다.

채택하지 않는다. 버전은 Embedded 바이너리를 Compose 이미지와 같은 18.6으로 맞춰 차이를 줄인다.

### 대안 2: H2 PostgreSQL 호환 모드

- 장점: 가장 가볍다.
- 단점: 제약·잠금·SQL 방언이 실제 PostgreSQL과 달라, DB 제약을 정합성 수단으로 실험하는 이 프로젝트에서는 테스트가 잘못된 확신을 준다.

채택하지 않는다.

### 대안 3: `bootRun` + 셸 스크립트(`curl`, `jq`) E2E

- 장점: 수동 확인 스크립트를 거의 그대로 쓴다.
- 단점: 단언이 약하고 실패 원인을 찾기 어렵다. 실행 전후 환경 정리를 스크립트가 따로 책임져야 한다. 앱이 호스트에서 돌아 자원 상한을 걸 수 없다.

채택하지 않는다.

### 대안 4: E2E도 k6로 작성

- 장점: E2E 시나리오를 부하 시나리오로 그대로 재사용한다.
- 단점: Redis·DB 상태 확인 같은 정확성 단언에 맞지 않는다. 정확성 테스트와 부하 테스트는 실패 조건이 다르다.

채택하지 않는다. 시나리오 흐름(담기 → 주문 → 재요청)은 성능 스펙에서 k6로 다시 쓴다.

### 대안 5: Spring Boot Docker Compose 지원(`spring-boot-docker-compose`)

- 장점: `bootRun`이 Compose 서비스를 자동으로 띄운다.
- 단점: 앱이 컨테이너 밖에서 돌아 E2E·성능 측정의 앱 자원을 고정할 수 없다.

채택하지 않는다.

### 대안 6: 앱 이미지를 `bootBuildImage`(Buildpacks)로 생성

- 장점: Dockerfile이 필요 없다.
- 단점: 빌드가 느리고, Buildpacks의 메모리 계산기가 JVM 옵션을 정해 측정 조건을 직접 통제하기 어렵다.

채택하지 않는다.

## 결과

- `./gradlew test`는 Docker 없이 실제 PostgreSQL로 돈다. 첫 실행에 PostgreSQL 바이너리를 내려받는다.
- `./gradlew e2eTest`는 Docker가 필요하고, 첫 실행에 이미지를 내려받고 앱 이미지를 빌드한다.
- 실제 Redis 직렬화·TTL과 빈 DB에 대한 마이그레이션 적용을 E2E가 자동으로 확인한다. PRD의 해당 알려진 한계가 줄어든다.
- 성능 측정 스펙은 Compose 환경을 그대로 가져다 쓴다.
