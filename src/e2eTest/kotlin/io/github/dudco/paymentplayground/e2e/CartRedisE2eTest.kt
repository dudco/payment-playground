package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
}

/** E1·E2가 쓰는 장바구니: `americano` 2개, `cake` 1개. */
const val CART_LINES = """[{"productId":"americano","quantity":2},{"productId":"cake","quantity":1}]"""
const val CART_BODY = """{"lines":$CART_LINES}"""
