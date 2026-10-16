package io.github.dudco.paymentplayground.e2e

import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * E2E를 돌리는 DB 스택. Compose 프로필·서비스 이름과, 두 DB에서 표현이 다른 SQL 조각을 담는다.
 * 테스트의 SQL은 두 DB에서 같은 문장을 쓰고, 다른 부분만 이 조각으로 감싼다.
 */
enum class E2eDb(val profile: String, val appService: String, val dbService: String, val dbPort: Int) {
	MYSQL("mysql", "app-mysql", "mysql", 3306) {
		override fun jdbcUrl(host: String, port: Int) =
			"jdbc:mysql://$host:$port/payment_playground?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true"

		// Hibernate는 UUID를 상위·하위 64비트 순서의 binary(16)으로 저장한다. UUID_TO_BIN의 기본(swap 없음)과 같다.
		override fun uuidParam() = "UUID_TO_BIN(?)"

		override fun newUuid() = "UUID_TO_BIN(UUID())"

		override fun now() = "CURRENT_TIMESTAMP(6)"

		// datetime(6)은 시간대가 없는 값이고 앱은 UTC로 저장한다.
		override fun readInstant(rs: ResultSet, column: String): Instant =
			rs.getObject(column, LocalDateTime::class.java).toInstant(ZoneOffset.UTC)
	},
	POSTGRESQL("postgresql", "app-postgresql", "postgres", 5432) {
		override fun jdbcUrl(host: String, port: Int) = "jdbc:postgresql://$host:$port/payment_playground"

		override fun uuidParam() = "CAST(? AS uuid)"

		override fun newUuid() = "gen_random_uuid()"

		override fun now() = "now()"

		override fun readInstant(rs: ResultSet, column: String): Instant =
			rs.getObject(column, OffsetDateTime::class.java).toInstant()
	};

	abstract fun jdbcUrl(host: String, port: Int): String

	/** UUID 문자열 파라미터 `?`를 이 DB의 ID 열과 비교할 수 있는 값으로 바꾸는 식. */
	abstract fun uuidParam(): String

	/** 새 ID를 만드는 식. 제약 확인용 행을 직접 넣을 때 쓴다. */
	abstract fun newUuid(): String

	/** 현재 시각 식. */
	abstract fun now(): String

	/** 시각 열을 [Instant]로 읽는다. */
	abstract fun readInstant(rs: ResultSet, column: String): Instant

	companion object {
		/** 시스템 속성 `e2e.db`(Gradle `e2eTestMysql`·`e2eTestPostgresql`이 넘긴다)로 정한다. */
		fun current(): E2eDb {
			val value = System.getProperty("e2e.db")
			return entries.firstOrNull { it.profile == value }
				?: error("시스템 속성 e2e.db가 mysql 또는 postgresql이어야 합니다: $value")
		}
	}
}
