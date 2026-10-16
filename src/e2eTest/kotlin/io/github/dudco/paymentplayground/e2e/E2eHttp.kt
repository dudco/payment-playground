package io.github.dudco.paymentplayground.e2e

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** E2E 스택의 앱에 HTTP 요청을 보낸다. 고객 ID는 항상 `X-Customer-ID` 헤더로 넘긴다. */
object E2eHttp {
	private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
	private val mapper: JsonMapper = JsonMapper.builder().build()

	fun get(path: String, customerId: String): HttpResponse<String> =
		send(request(path, customerId).GET().build())

	fun post(
		path: String,
		customerId: String,
		body: String?,
		headers: Map<String, String> = emptyMap(),
	): HttpResponse<String> {
		val builder = request(path, customerId)
		headers.forEach { (name, value) -> builder.header(name, value) }
		if (body == null) {
			builder.POST(HttpRequest.BodyPublishers.noBody())
		} else {
			builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
		}
		return send(builder.build())
	}

	fun json(text: String): JsonNode = mapper.readTree(text)

	private fun request(path: String, customerId: String): HttpRequest.Builder =
		HttpRequest.newBuilder(URI.create(E2eStack.baseUrl + path))
			.timeout(Duration.ofSeconds(10))
			.header("X-Customer-ID", customerId)

	private fun send(request: HttpRequest): HttpResponse<String> =
		client.send(request, HttpResponse.BodyHandlers.ofString())
}

/** 테스트끼리 데이터를 지우지 않는 대신, 테스트마다 다른 고객 ID를 쓴다. */
fun newCustomerId(): String = "e2e-${UUID.randomUUID()}"
