package io.github.dudco.paymentplayground.payment.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PaymentTest {
	private val id = UUID.randomUUID()
	private val at = Instant.parse("2026-12-22T03:10:01.123456789Z")

	@Test
	fun `승인과 거절은 서로 다른 필드만 가진다`() {
		val paid = Payment.approved(id, 15000L, "pg-1", at, at.plusSeconds(1))
		assertEquals(PaymentMethod.ONLINE_CARD, paid.method)
		assertEquals(PaymentStatus.APPROVED, paid.status)
		assertEquals(15000L, paid.amount)
		assertEquals("pg-1", paid.providerTransactionId)
		assertEquals(Instant.parse("2026-12-22T03:10:01.123456Z"), paid.approvedAt)
		assertEquals(Instant.parse("2026-12-22T03:10:02.123456Z"), paid.createdAt)
		assertNull(paid.failureCode)
		assertNull(paid.failureMessage)

		val failed = Payment.failed(id, 0L, "CARD_DECLINED", "카드 승인이 거절되었습니다.", at)
		assertEquals(PaymentStatus.FAILED, failed.status)
		assertEquals(0L, failed.amount)
		assertEquals("CARD_DECLINED", failed.failureCode)
		assertEquals("카드 승인이 거절되었습니다.", failed.failureMessage)
		assertNull(failed.providerTransactionId)
		assertNull(failed.approvedAt)
	}

	@Test
	fun `음수 금액과 비어 있는 결과는 저장 전에 차단한다`() {
		assertFailsWith<IllegalArgumentException> { Payment.approved(id, -1L, "pg-1", at, at) }
		assertFailsWith<IllegalArgumentException> { Payment.failed(id, -1L, "code", "거절", at) }
		assertFailsWith<IllegalArgumentException> { Payment.approved(id, 1L, "", at, at) }
		assertFailsWith<IllegalArgumentException> { Payment.failed(id, 1L, " ", "거절", at) }
		assertFailsWith<IllegalArgumentException> { Payment.failed(id, 1L, "code", " ", at) }
	}
}
