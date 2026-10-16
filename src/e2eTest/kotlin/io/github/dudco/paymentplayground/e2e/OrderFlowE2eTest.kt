package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 장바구니(Redis) → 주문(DB) → 장바구니 삭제(Redis)로 이어지는 흐름과 저장 후 재조회 (E2E 명세 5장 E2). */
@ExtendWith(AppLogsOnFailure::class)
class OrderFlowE2eTest {
	private val db = E2eStack.db

	@Test
	fun `E2 주문이 두 저장소에 걸쳐 이어진다`() {
		val customerId = newCustomerId()
		// 장바구니 TTL이 짧으므로(10초) 저장 직후 바로 주문한다.
		val key = E2eHttp.json(E2eHttp.post("/cart", customerId, CART_BODY).body())["idempotencyKey"].stringValue()

		val res = E2eHttp.post("/orders", customerId, null, mapOf("Idempotency-Key" to key))

		assertEquals(201, res.statusCode(), res.body())
		val order = E2eHttp.json(res.body())
		val orderId = order["orderId"].stringValue()
		assertEquals("/orders/$orderId", res.headers().firstValue("Location").orElse(null))
		assertEquals(0L, E2eStack.redis().exists("cart:$customerId"))

		E2eStack.jdbc { c ->
			c.prepareStatement("SELECT status, created_at FROM orders WHERE idempotency_key = ? AND id = ${db.uuidParam()}").use { ps ->
				ps.setString(1, key)
				ps.setString(2, orderId)
				ps.executeQuery().use { rs ->
					assertTrue(rs.next(), "orderId·멱등키가 같은 주문 행이 없다")
					assertEquals("CREATED", rs.getString("status"))
					// 두 DB의 시각 저장 방식(MySQL datetime(6) UTC, PostgreSQL timestamptz)이 응답과 같은 순간을 돌려준다.
					assertEquals(Instant.parse(order["createdAt"].stringValue()), db.readInstant(rs, "created_at"))
					assertFalse(rs.next())
				}
			}
			assertEquals(1, c.count("SELECT count(*) FROM orders WHERE idempotency_key = ?", key))
			assertEquals(2, c.count("SELECT count(*) FROM order_lines WHERE order_id = ${db.uuidParam()}", orderId))
		}

		// 다시 읽을 때 지연 로딩되는 라인까지 트랜잭션 안에서 읽혀야 한다.
		val fetched = E2eHttp.get("/orders/$orderId", customerId)
		assertEquals(200, fetched.statusCode(), fetched.body())
		val fetchedOrder = E2eHttp.json(fetched.body())
		assertEquals(order, fetchedOrder)
		val lines = fetchedOrder["lines"]
		assertEquals(listOf("americano", "cake"), (0 until lines.size()).map { lines[it]["productId"].stringValue() })
	}

	private fun java.sql.Connection.count(sql: String, param: String): Int =
		prepareStatement(sql).use { ps ->
			ps.setString(1, param)
			ps.executeQuery().use { rs ->
				rs.next()
				rs.getInt(1)
			}
		}
}
