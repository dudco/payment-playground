package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** 실제 Redis에 장바구니가 저장되는 형식과 TTL (E2E 명세 5장 E1·E3). */
@ExtendWith(AppLogsOnFailure::class)
class CartRedisE2eTest {

	@Test
	fun `E1 장바구니 저장이 실제 Redis에 남는다`() {
		val customerId = newCustomerId()

		val res = E2eHttp.post("/cart", customerId, CART_BODY)

		assertEquals(200, res.statusCode(), res.body())
		val response = E2eHttp.json(res.body())
		assertNotNull(response["idempotencyKey"].stringValue())
		val key = "cart:$customerId"
		val ttl = E2eStack.redis().ttl(key)
		assertTrue(ttl in 1L..E2eStack.cartTtl.seconds, "TTL: $ttl")
		val storedText = E2eStack.redis().get(key)
		val stored = E2eHttp.json(storedText)
		assertEquals(response["idempotencyKey"], stored["idempotencyKey"])
		assertEquals(E2eHttp.json(CART_LINES), stored["lines"])
		assertFalse(storedText.contains("productName"), storedText)
		assertFalse(storedText.contains("price"), storedText)
	}
	@Test
	fun `E3 장바구니가 TTL로 만료된다`() {
		val customerId = newCustomerId()
		val key = E2eHttp.json(E2eHttp.post("/cart", customerId, CART_BODY).body())["idempotencyKey"].stringValue()

		waitUntilExpired("cart:$customerId")

		val cart = E2eHttp.get("/cart", customerId)
		assertEquals(200, cart.statusCode(), cart.body())
		val body = E2eHttp.json(cart.body())
		assertTrue(body["idempotencyKey"].isNull, cart.body())
		assertTrue(body["expiresAt"].isNull, cart.body())
		assertEquals(0, body["lines"].size(), cart.body())
		assertEquals(0L, body["totalAmount"].longValue(), cart.body())

		val order = E2eHttp.post("/orders", customerId, null, mapOf("Idempotency-Key" to key))
		assertEquals(404, order.statusCode(), order.body())
		assertEquals("CART_NOT_FOUND", E2eHttp.json(order.body())["code"].stringValue())
	}

	/** 키가 사라질 때까지 0.5초 간격으로 확인한다. TTL + 5초 안에 사라지지 않으면 실패한다. */
	private fun waitUntilExpired(key: String) {
		val deadline = Instant.now().plus(E2eStack.cartTtl).plusSeconds(5)
		while (E2eStack.redis().exists(key) != 0L) {
			if (Instant.now().isAfter(deadline)) fail("$key 가 TTL(${E2eStack.cartTtl.seconds}초) + 5초 안에 만료되지 않았다")
			Thread.sleep(500)
		}
	}
}

/** E1·E2가 쓰는 장바구니: `americano` 2개, `cake` 1개. */
const val CART_LINES = """[{"productId":"americano","quantity":2},{"productId":"cake","quantity":1}]"""
const val CART_BODY = """{"lines":$CART_LINES}"""
