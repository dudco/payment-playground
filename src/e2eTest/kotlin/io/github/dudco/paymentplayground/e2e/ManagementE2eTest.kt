package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import kotlin.test.assertEquals

@ExtendWith(AppLogsOnFailure::class)
class ManagementE2eTest {
	@Test
	fun `기본 앱 포트에 관리 경로를 열지 않는다`() {
		for (path in listOf("/actuator", "/actuator/health", "/actuator/prometheus")) {
			assertEquals(404, E2eHttp.get(path, newCustomerId()).statusCode(), path)
		}
	}
}
