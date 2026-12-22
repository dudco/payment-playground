package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import tools.jackson.databind.JsonNode
import java.net.http.HttpResponse
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@ExtendWith(AppLogsOnFailure::class)
class PaymentFlowE2eTest {
	private val db = E2eStack.db

	@Test
	fun `E5 승인과 재호출은 같은 결제 한 건으로 남는다`() {
		val order = order()
		val created = pay(order)
		val payment = created.json(201)
		val id = payment["paymentId"].stringValue()
		assertEquals("/payments/$id", created.headers().firstValue("Location").orElse(null))
		assertEquals(order.id, payment["orderId"].stringValue())
		assertEquals("APPROVED", payment["status"].stringValue())
		assertEquals(15000L, payment["amount"].longValue())
		val replay = pay(order)
		assertEquals(payment, replay.json(200))
		assertFalse(replay.headers().firstValue("Location").isPresent)

		val location = created.headers().firstValue("Location").orElseThrow()
		assertEquals(payment, E2eHttp.get(location, order.customer).json(200))
		val current = E2eHttp.get("/orders/${order.id}", order.customer).json(200)
		assertEquals(order.id, current["orderId"].stringValue())
		assertEquals("PAID", current["status"].stringValue())
		val repeated = E2eHttp.post("/orders", order.customer, null, mapOf("Idempotency-Key" to order.key))
		assertEquals(current, repeated.json(200))

		val state = snapshot(order)
		assertEquals("PAID", state.status)
		assertEquals(listOf("APPROVED"), state.attempts)
		val pg = state.events.single()
		assertEquals("APPROVED", pg["result"].stringValue())
		assertEquals(15000L, pg["amount"].longValue())
		assertEquals(payment["providerTransactionId"], pg["providerTransactionId"])
		val approvedAt = Instant.parse(pg["decidedAt"].stringValue())
		assertEquals(approvedAt, Instant.parse(payment["approvedAt"].stringValue()))
		assertEquals(approvedAt, state.updatedAt)
		E2eStack.jdbc { c ->
			val sql = "SELECT * FROM payments WHERE id = ${db.uuidParam()} AND order_id = ${db.uuidParam()}"
			c.prepareStatement(sql).use { ps ->
				ps.setString(1, id)
				ps.setString(2, order.id)
				ps.executeQuery().use { rs ->
					assertTrue(rs.next())
					assertEquals(15000L, rs.getLong("amount"))
					assertEquals(pg["providerTransactionId"].stringValue(), rs.getString("provider_transaction_id"))
					assertEquals(approvedAt, db.readInstant(rs, "approved_at"))
					assertEquals(Instant.parse(payment["createdAt"].stringValue()), db.readInstant(rs, "created_at"))
				}
			}
		}
	}

	@Test
	fun `E6 거절 뒤 승인해도 과거 거절을 별도로 조회할 수 있다`() {
		val order = order()
		val initial = snapshot(order)
		val failed = pay(order, token = "fake_decline").json(201)
		assertEquals("FAILED", failed["status"].stringValue())
		assertEquals("CARD_DECLINED", failed["failureCode"].stringValue())
		assertTrue(failed["providerTransactionId"].isNull && failed["approvedAt"].isNull)
		val declined = snapshot(order)
		assertEquals("CREATED", declined.status)
		assertEquals(initial.updatedAt, declined.updatedAt)
		assertEquals(listOf("FAILED"), declined.attempts)

		val approved = pay(order).json(201)
		assertEquals("APPROVED", approved["status"].stringValue())
		assertNotEquals(failed["paymentId"], approved["paymentId"])
		assertEquals(approved, pay(order, token = "fake_decline").json(200))
		for (payment in listOf(failed, approved)) {
			val path = "/payments/${payment["paymentId"].stringValue()}"
			assertEquals(payment, E2eHttp.get(path, order.customer).json(200))
		}
		val state = snapshot(order)
		assertEquals("PAID", state.status)
		assertEquals(listOf("APPROVED", "FAILED"), state.attempts)
		assertEquals(listOf("FAILED", "APPROVED"), state.events.map { it["result"].stringValue() })
		assertTrue(state.events.first()["providerTransactionId"].isNull)
		assertEquals(approved["providerTransactionId"], state.events.last()["providerTransactionId"])
	}

	@Test
	fun `E7 타인과 본인의 다른 주문 키를 금액보다 먼저 차단한다`() {
		val first = order()
		val second = order(first.customer)
		val other = newCustomerId()
		val failed = pay(first, token = "fake_decline").json(201)
		val approved = pay(first).json(201)
		val before = snapshot(first)
		val untouched = snapshot(second)
		for (amount in listOf(15000, 14999)) {
			val denied = pay(first.copy(customer = other), amount).json(404)
			assertEquals("ORDER_NOT_FOUND", denied["code"].stringValue())
			assertEquals(denied, pay(first.copy(key = "missing"), amount).json(404))
			val mismatch = pay(first.copy(key = second.key), amount).json(409)
			assertEquals("IDEMPOTENCY_KEY_MISMATCH", mismatch["code"].stringValue())
		}
		val absent = E2eHttp.get("/payments/bad-id", other).json(404)
		assertEquals("PAYMENT_NOT_FOUND", absent["code"].stringValue())
		for (payment in listOf(failed, approved)) {
			assertEquals(absent, E2eHttp.get("/payments/${payment["paymentId"].stringValue()}", other).json(404))
		}
		assertEquals(before, snapshot(first))
		assertEquals(untouched, snapshot(second))
	}

	@Test
	fun `E9 미결제와 거절 및 승인 후에도 금액이 다르면 PG와 DB가 그대로다`() {
		val order = order()
		fun checkMismatch(attempts: Int) {
			val before = snapshot(order)
			assertEquals(attempts, before.attempts.size)
			assertEquals(attempts, before.events.size)
			for (amount in listOf(14999, 15001)) {
				assertEquals("PAYMENT_AMOUNT_MISMATCH", pay(order, amount).json(422)["code"].stringValue())
				assertEquals(before, snapshot(order))
			}
		}
		checkMismatch(0)
		assertEquals("FAILED", pay(order, token = "fake_decline").json(201)["status"].stringValue())
		checkMismatch(1)
		val approved = pay(order).json(201)
		checkMismatch(2)
		assertEquals(approved, pay(order).json(200))
	}

	private data class Purchase(val customer: String, val key: String, val id: String)

	private fun order(customer: String = newCustomerId()): Purchase {
		val key = E2eHttp.json(E2eHttp.post("/cart", customer, CART_BODY).body())["idempotencyKey"].stringValue()
		val order = E2eHttp.post("/orders", customer, null, mapOf("Idempotency-Key" to key)).json(201)
		assertEquals(15000L, order["totalAmount"].longValue())
		assertEquals(key, order["idempotencyKey"].stringValue())
		return Purchase(customer, key, order["orderId"].stringValue())
	}

	private fun pay(order: Purchase, amount: Int = 15000, token: String = "fake_approve") =
		E2eHttp.post(
			"/payments", order.customer,
			"""{"orderId":"${order.id}","method":"ONLINE_CARD","amount":$amount,"paymentToken":"$token"}""",
			mapOf("Idempotency-Key" to order.key),
		)

	private fun HttpResponse<String>.json(expected: Int): JsonNode {
		assertEquals(expected, statusCode(), body())
		return E2eHttp.json(body())
	}

	private data class Snapshot(
		val status: String,
		val updatedAt: Instant,
		val attempts: List<String>,
		val events: List<JsonNode>,
	)

	private fun snapshot(order: Purchase): Snapshot {
		val logs = E2eStack.appLogs()
		check(logs.isNotBlank() && !logs.startsWith("(")) { "앱 로그를 읽을 수 없음" }
		val events = logs.lineSequence()
			.filter { it.contains("payment.fakepg") }
			.map { E2eHttp.json(it.substring(it.indexOf('{'))) }
			.filter { it["orderId"].stringValue() == order.id }
			.toList()
		return E2eStack.jdbc { c ->
			val sql = """
				SELECT o.status, o.updated_at, p.status AS attempt
				FROM orders o LEFT JOIN payments p ON o.id = p.order_id
				WHERE o.id = ${db.uuidParam()} ORDER BY p.status
			""".trimIndent()
			c.prepareStatement(sql).use { ps ->
				ps.setString(1, order.id)
				ps.executeQuery().use { rs ->
					assertTrue(rs.next())
					val status = rs.getString("status")
					val updatedAt = db.readInstant(rs, "updated_at")
					val attempts = buildList {
						do {
							rs.getString("attempt")?.let { add(it) }
						} while (rs.next())
					}
					Snapshot(status, updatedAt, attempts, events)
				}
			}
		}
	}
}
