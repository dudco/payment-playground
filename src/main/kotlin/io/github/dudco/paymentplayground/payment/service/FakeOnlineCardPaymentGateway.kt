package io.github.dudco.paymentplayground.payment.service

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.UUID

/** 호출마다 독립된 결과를 남긴다. 재호출 제어는 결제 서비스의 책임이다. */
@Component
class FakeOnlineCardPaymentGateway(
	private val clock: Clock,
	private val properties: FakePgProperties,
	private val sleep: (Duration) -> Unit,
) : OnlineCardPaymentGateway {
	@Autowired
	constructor(clock: Clock, properties: FakePgProperties) : this(clock, properties, Thread::sleep)

	private val log = LoggerFactory.getLogger("payment.fakepg")
	private val json = JsonMapper.builder().build()

	override fun approve(command: OnlineCardApprovalCommand): PaymentApprovalResult {
		require(supports(command.paymentToken))
		if (!properties.delay.isZero) {
			try {
				sleep(properties.delay)
			} catch (e: InterruptedException) {
				Thread.currentThread().interrupt()
				throw e
			}
		}

		val at = clock.instant().truncatedTo(ChronoUnit.MICROS)
		val transactionId = if (command.paymentToken == "fake_approve") UUID.randomUUID().toString() else null
		// 요청 객체를 직렬화하지 않고 대사에 필요한 값만 남긴다.
		val record = json.createObjectNode()
			.put("orderId", command.orderId.toString())
			.put("amount", command.amount)
			.put("result", if (transactionId == null) "FAILED" else "APPROVED")
			.put("providerTransactionId", transactionId)
			.put("decidedAt", at.toString())
		log.info("{}", record)

		return if (transactionId != null) {
			PaymentApprovalResult.Approved(transactionId, at)
		} else {
			PaymentApprovalResult.Declined("CARD_DECLINED", "카드 승인이 거절되었습니다.")
		}
	}

	companion object {
		fun supports(token: String) = token == "fake_approve" || token == "fake_decline"
	}
}
