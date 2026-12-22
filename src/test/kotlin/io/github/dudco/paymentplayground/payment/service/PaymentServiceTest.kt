package io.github.dudco.paymentplayground.payment.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.dudco.paymentplayground.cart.repository.InMemoryCartRepository
import io.github.dudco.paymentplayground.cart.service.CartService
import io.github.dudco.paymentplayground.order.ORDER_TEST_NOW
import io.github.dudco.paymentplayground.order.domain.OrderStatus
import io.github.dudco.paymentplayground.order.repository.InMemoryOrderRepository
import io.github.dudco.paymentplayground.order.saveDefaultCart
import io.github.dudco.paymentplayground.order.service.OrderService
import io.github.dudco.paymentplayground.payment.domain.Payment
import io.github.dudco.paymentplayground.payment.repository.InMemoryPaymentRepository
import io.github.dudco.paymentplayground.product.repository.MutableProductRepository
import io.github.dudco.paymentplayground.support.DomainException
import io.github.dudco.paymentplayground.support.MutableClock
import io.github.dudco.paymentplayground.support.NoOpTransactionManager
import io.github.dudco.paymentplayground.support.ProcessingException
import io.github.dudco.paymentplayground.support.SequentialIdempotencyKeyGenerator
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaymentServiceTest {
	private val clock = MutableClock(ORDER_TEST_NOW)
	private val orders = InMemoryOrderRepository()
	private val carts = InMemoryCartRepository(clock)
	private val catalog = MutableProductRepository()
	private val orderService = OrderService(
		orders, carts, CartService(carts, catalog, SequentialIdempotencyKeyGenerator(), clock),
		catalog, TransactionTemplate(NoOpTransactionManager()), clock,
	)
	private val customer = "customer-001"
	private val key = "key-1"
	private val order = run {
		carts.saveDefaultCart()
		orderService.place(customer, key)
		orders.saved.single()
	}
	private val id = checkNotNull(order.id)
	private val approve = PaymentCommand(id, 15000L, "ONLINE_CARD", "fake_approve")
	private val decline = approve.copy(paymentToken = "fake_decline")
	private val payments = InMemoryPaymentRepository()
	private val pg = FakeOnlineCardPaymentGateway(clock, FakePgProperties())
	private val calls = mutableListOf<OnlineCardApprovalCommand>()
	private val gateway = OnlineCardPaymentGateway { calls.add(it); pg.approve(it) }
	private val service = serviceWith()

	private fun serviceWith(
		card: OnlineCardPaymentGateway = gateway,
		tx: PlatformTransactionManager = NoOpTransactionManager(),
	) = PaymentService(orders, orderService, payments, card, TransactionTemplate(tx), clock)

	private fun snapshot() = listOf(calls.size, payments.attempts, order.status, order.updatedAt)

	private fun expectUnchanged(code: String, block: () -> Unit) {
		val before = snapshot()
		assertEquals(code, assertFailsWith<DomainException> { block() }.code)
		assertEquals(before, snapshot())
	}

	@Test
	fun `거절 두 번 후 승인과 재호출을 구분한다`() {
		clock.now = ORDER_TEST_NOW.plusSeconds(5)
		val first = service.create(customer, key, decline)
		assertTrue(first.created)
		val second = service.create(customer, key, decline)
		assertEquals(OrderStatus.CREATED, order.status)
		assertEquals(ORDER_TEST_NOW, order.updatedAt)
		val approval = service.create(customer, key, approve)
		val replay = service.create(customer, key, decline)

		assertEquals(listOf("FAILED", "FAILED", "APPROVED"), payments.saved.map { it.status.name })
		assertEquals(3, payments.saved.map { it.id }.distinct().size)
		assertTrue(approval.created)
		assertFalse(replay.created)
		assertEquals(approval.payment, replay.payment)
		assertEquals(OrderStatus.PAID, order.status)
		assertEquals(clock.now, order.updatedAt)
		assertEquals(first.payment, service.get(customer, first.payment.paymentId))
		assertEquals(second.payment, service.get(customer, second.payment.paymentId))
		assertEquals(approval.payment, service.get(customer, approval.payment.paymentId))
		assertEquals(3, calls.size)
		assertTrue(calls.all { it.orderId == id && it.amount == 15000L })
		assertFalse(approve.toString().contains("fake_approve"))
	}

	@Test
	fun `금액보다 소유권과 주문 ID를 먼저 검증한다`() {
		val wrong = approve.copy(amount = 14999)
		expectUnchanged("ORDER_NOT_FOUND") { service.create(customer, "missing", wrong) }
		expectUnchanged("ORDER_NOT_FOUND") { service.create("other", key, wrong) }
		carts.saveDefaultCart(key = "key-2")
		orderService.place(customer, "key-2")
		expectUnchanged("IDEMPOTENCY_KEY_MISMATCH") { service.create(customer, "key-2", wrong) }
	}

	@Test
	fun `거절 이후와 승인 이후에도 1원 차이는 기존 결과로 대체하지 않는다`() {
		fun checkAmounts() {
			for (amount in listOf(14999L, 15001L)) {
				expectUnchanged("PAYMENT_AMOUNT_MISMATCH") { service.create(customer, key, approve.copy(amount = amount)) }
			}
		}
		checkAmounts()
		service.create(customer, key, decline)
		checkAmounts()
		service.create(customer, key, approve)
		checkAmounts()
	}

	@Test
	fun `결제 상태가 승인 건수나 금액과 다르면 재승인하지 않는다`() {
		fun conflict() = expectUnchanged("PAYMENT_STATE_CONFLICT") { service.create(customer, key, approve) }
		order.markPaid(clock.now)
		conflict()
		payments.save(Payment.approved(id, 14999, "pg-1", clock.now, clock.now))
		conflict()
		payments.save(Payment.approved(id, 15000, "pg-2", clock.now, clock.now))
		conflict()
	}

	@Test
	fun `미결제 주문에 승인이 남아 있으면 충돌이다`() {
		payments.save(Payment.approved(id, 15000, "pg-1", clock.now, clock.now))
		expectUnchanged("PAYMENT_STATE_CONFLICT") { service.create(customer, key, approve) }
	}

	@Test
	fun `타인의 결제와 거절 이력 및 없는 결제를 노출하지 않는다`() {
		for (cmd in listOf(decline, approve)) {
			val paymentId = service.create(customer, key, cmd).payment.paymentId
			expectUnchanged("PAYMENT_NOT_FOUND") { service.get("other", paymentId) }
		}
		expectUnchanged("PAYMENT_NOT_FOUND") { service.get(customer, UUID.randomUUID().toString()) }
		expectUnchanged("PAYMENT_NOT_FOUND") { service.get(customer, "bad") }
	}

	@Test
	fun `승인 직후 저장 실패는 거절이 아니며 PG 승인 기록은 남는다`() {
		val logger = LoggerFactory.getLogger("payment.fakepg") as Logger
		val appender = ListAppender<ILoggingEvent>()
		appender.start()
		logger.addAppender(appender)
		try {
			payments.failOnSave = true
			val error = assertFailsWith<ProcessingException> { service.create(customer, key, approve) }
			assertEquals("PAYMENT_PROCESSING_ERROR", error.code)
			assertTrue(appender.list.single().formattedMessage.contains("APPROVED"))
			assertEquals(1, calls.size)
			assertEquals(1, payments.attempts)
			assertTrue(payments.saved.isEmpty())
		} finally {
			logger.detachAppender(appender)
			appender.stop()
		}
	}

	@Test
	fun `PG 예외는 자동 재시도하거나 거절로 저장하지 않는다`() {
		val broken = serviceWith(OnlineCardPaymentGateway { calls.add(it); error("응답 유실") })
		val e = assertFailsWith<ProcessingException> { broken.create(customer, key, approve) }
		assertEquals("PAYMENT_PROCESSING_ERROR", e.code)
		assertEquals(1, calls.size)
		assertEquals(0, payments.attempts)
	}

	@Test
	fun `커밋 실패 시 성공 응답이나 재승인이 없다`() {
		val broken = serviceWith(tx = object : PlatformTransactionManager by NoOpTransactionManager() {
			override fun commit(status: TransactionStatus) = throw TransactionSystemException("commit failed")
		})
		val e = assertFailsWith<ProcessingException> { broken.create(customer, key, approve) }
		assertEquals("PAYMENT_PROCESSING_ERROR", e.code)
		assertEquals(1, calls.size)
		assertEquals(1, payments.attempts)
	}
}
