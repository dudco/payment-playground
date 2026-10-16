package io.github.dudco.paymentplayground.e2e

import io.lettuce.core.RedisClient
import io.lettuce.core.api.sync.RedisCommands
import org.testcontainers.containers.ComposeContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration

/**
 * E2E용 Compose 스택. 처음 접근할 때 `compose.yaml`을 [db] 프로필로 한 번 띄우고, 같은 JVM의 모든 E2E 테스트가 공유한다.
 * JVM이 끝날 때 컨테이너·네트워크·볼륨을 지운다.
 *
 * `compose.override.yaml`(로컬 개발 포트)은 합치지 않는다. 그래서 로컬 개발 스택과 포트가 겹치지 않는다.
 */
object E2eStack {
	/** E2E 스택의 장바구니 TTL. 만료 시나리오(E3)를 기다릴 수 있도록 짧게 둔다. */
	val cartTtl: Duration = Duration.ofSeconds(10)

	val db: E2eDb = E2eDb.current()

	private const val APP_PORT = 8080
	private const val REDIS_PORT = 6379
	private val appInstance = instance(db.appService)
	private val dbInstance = instance(db.dbService)
	private val redisInstance = instance("redis")

	private val compose: ComposeContainer = ComposeContainer(composeFile())
		.withEnv("COMPOSE_PROFILES", db.profile)
		.withEnv("CART_TTL", "${cartTtl.seconds}s")
		.withBuild(true)
		.withRemoveVolumes(true)
		.withExposedService(
			appInstance, APP_PORT,
			Wait.forHttp("/products").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)),
		)
		.withExposedService(dbInstance, db.dbPort)
		.withExposedService(redisInstance, REDIS_PORT)

	init {
		compose.start()
		Runtime.getRuntime().addShutdownHook(Thread { compose.stop() })
	}

	val baseUrl: String = "http://${compose.getServiceHost(appInstance, APP_PORT)}:${compose.getServicePort(appInstance, APP_PORT)}"

	private val redisCommands: RedisCommands<String, String> by lazy {
		val host = compose.getServiceHost(redisInstance, REDIS_PORT)
		val port = compose.getServicePort(redisInstance, REDIS_PORT)
		RedisClient.create("redis://$host:$port").connect().sync()
	}

	private val jdbcUrl: String
		get() = db.jdbcUrl(compose.getServiceHost(dbInstance, db.dbPort), compose.getServicePort(dbInstance, db.dbPort))

	fun redis(): RedisCommands<String, String> = redisCommands

	/** 그 스택의 DB에 새 커넥션을 열어 [block]을 실행하고 닫는다. */
	fun <T> jdbc(block: (Connection) -> T): T = DriverManager.getConnection(jdbcUrl, "payment", "payment").use(block)

	/** 앱 컨테이너의 로그. 테스트가 실패했을 때 원인을 남기려고 쓴다. */
	fun appLogs(): String =
		compose.getContainerByServiceName(appInstance).map { it.logs }.orElse("(앱 컨테이너를 찾지 못했습니다)")

	private fun composeFile(): File {
		val projectDir = System.getProperty("e2e.projectDir") ?: error("시스템 속성 e2e.projectDir가 없습니다.")
		return File(projectDir, "compose.yaml")
	}

	/** Compose v2의 컨테이너 이름은 `<서비스>-<번호>`다. 서비스마다 하나만 띄운다. */
	private fun instance(service: String) = "$service-1"
}
