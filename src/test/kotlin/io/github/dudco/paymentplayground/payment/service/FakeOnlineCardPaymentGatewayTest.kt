package io.github.dudco.paymentplayground.payment.service

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.dudco.paymentplayground.support.MutableClock
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FakeOnlineCardPaymentGatewayTest {
	private val clock = MutableClock(Instant.parse("2026-12-22T00:00:00.123456789Z"))
	private val logger = LoggerFactory.getLogger("payment.fakepg") as Logger
	private val appender = ListAppender<ILoggingEvent>().also { it.start(); logger.addAppender(it) }
	private val json = JsonMapper.builder().build()
	private val command = OnlineCardApprovalCommand(UUID.randomUUID(), 15000L, "fake_approve")
	private val waits = mutableListOf<Duration>()
	private val delay = Duration.ofMillis(500)
	private val pg = FakeOnlineCardPaymentGateway(clock, FakePgProperties(delay)) {
		waits.add(it)
		clock.now = clock.now.plus(it)
	}

	@AfterEach
	fun detach() {
		logger.detachAppender(appender)
		appender.stop()
	}

	@Test
	fun `같은 주문을 두 번 승인하면 대기 후 서로 다른 거래가 두 건 기록된다`() {
		val first = assertIs<PaymentApprovalResult.Approved>(pg.approve(command))
		val second = assertIs<PaymentApprovalResult.Approved>(pg.approve(command))
		assertNotEquals(first.providerTransactionId, second.providerTransactionId)
		assertEquals(Instant.parse("2026-12-22T00:00:00.623456Z"), first.approvedAt)
		assertEquals(listOf(delay, delay), waits)
		assertEquals(2, appender.list.size)
		assertFalse(command.toString().contains("fake_approve"))
		val record = json.readTree(appender.list.first().formattedMessage)
		assertEquals(setOf("orderId", "amount", "result", "providerTransactionId", "decidedAt"), record.propertyNames().toSet())
		assertEquals(command.orderId.toString(), record["orderId"].stringValue())
		assertEquals(15000L, record["amount"].longValue())
		assertEquals("APPROVED", record["result"].stringValue())
		assertEquals(first.providerTransactionId, record["providerTransactionId"].stringValue())
		assertEquals(first.approvedAt.toString(), record["decidedAt"].stringValue())
	}

	@Test
	fun `거절은 대기한 뒤 승인 거래 ID 없이 한 번 기록한다`() {
		val result = pg.approve(command.copy(paymentToken = "fake_decline"))
		assertEquals(PaymentApprovalResult.Declined("CARD_DECLINED", "카드 승인이 거절되었습니다."), result)
		assertEquals(listOf(delay), waits)
		val message = appender.list.single().formattedMessage
		assertFalse(message.contains("fake_decline"))
		val record = json.readTree(message)
		assertTrue(record["providerTransactionId"].isNull)
		assertEquals("FAILED", record["result"].stringValue())
	}

	@Test
	fun `잘못된 토큰과 대기 중단은 결제 결과를 남기지 않는다`() {
		assertFailsWith<IllegalArgumentException> { pg.approve(command.copy(paymentToken = "invalid")) }
		assertTrue(waits.isEmpty())
		val interrupted = FakeOnlineCardPaymentGateway(clock, FakePgProperties(delay)) { throw InterruptedException() }
		try {
			assertFailsWith<InterruptedException> { interrupted.approve(command) }
			assertTrue(Thread.currentThread().isInterrupted)
		} finally {
			Thread.interrupted()
		}
		assertTrue(appender.list.isEmpty())
	}

	@EnableConfigurationProperties(FakePgProperties::class)
	class Settings

	@Test
	fun `기본 지연은 대기를 생략하고 잘못된 설정은 기동을 막는다`() {
		val runner = ApplicationContextRunner().withUserConfiguration(Settings::class.java)
		runner.run {
			val props = it.getBean(FakePgProperties::class.java)
			assertEquals(Duration.ZERO, props.delay)
			FakeOnlineCardPaymentGateway(clock, props) { error("대기 호출") }.approve(command)
		}
		for (bad in listOf("-1ms", "bad")) {
			runner.withPropertyValues("payment-playground.fake-pg.delay=$bad").run { assertNotNull(it.startupFailure) }
		}
	}
}
