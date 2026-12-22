package io.github.dudco.paymentplayground.payment.service

import io.github.dudco.paymentplayground.order.domain.OrderStatus
import io.github.dudco.paymentplayground.order.domain.orderNotFound
import io.github.dudco.paymentplayground.order.repository.OrderRepository
import io.github.dudco.paymentplayground.order.service.OrderService
import io.github.dudco.paymentplayground.payment.domain.Payment
import io.github.dudco.paymentplayground.payment.domain.PaymentStatus
import io.github.dudco.paymentplayground.payment.domain.paymentAmountMismatch
import io.github.dudco.paymentplayground.payment.domain.paymentNotFound
import io.github.dudco.paymentplayground.payment.domain.paymentOrderMismatch
import io.github.dudco.paymentplayground.payment.domain.paymentProcessingError
import io.github.dudco.paymentplayground.payment.domain.paymentStateConflict
import io.github.dudco.paymentplayground.payment.repository.PaymentRepository
import io.github.dudco.paymentplayground.support.DomainException
import io.github.dudco.paymentplayground.support.InvalidRequestException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class PaymentCommand(val orderId: UUID, val amount: Long, val method: String, val paymentToken: String) {
	init {
		if (amount < 0 || method != "ONLINE_CARD" || !FakeOnlineCardPaymentGateway.supports(paymentToken)) {
			throw InvalidRequestException("결제 요청이 올바르지 않습니다.")
		}
	}

	override fun toString() = "PaymentCommand(orderId=$orderId, amount=$amount, method=$method)"
}

data class PaymentResult(
	val paymentId: String,
	val orderId: String,
	val method: String,
	val status: String,
	val amount: Long,
	val providerTransactionId: String?,
	val approvedAt: Instant?,
	val failureCode: String?,
	val failureMessage: String?,
	val createdAt: Instant,
)

data class CreatePaymentResult(val payment: PaymentResult, val created: Boolean)

private fun Payment.toResult() = PaymentResult(
	checkNotNull(id).toString(), orderId.toString(), method.name, status.name, amount,
	providerTransactionId, approvedAt, failureCode, failureMessage, createdAt,
)

@Service
class PaymentService(
	private val orders: OrderRepository,
	private val orderService: OrderService,
	private val payments: PaymentRepository,
	private val gateway: OnlineCardPaymentGateway,
	private val transactionTemplate: TransactionTemplate,
	private val clock: Clock,
) {
	/** 순차 요청 기준선. 같은 주문의 동시 승인 방지는 후속 실험에서 다룬다. */
	fun create(customerId: String, idempotencyKey: String, command: PaymentCommand): CreatePaymentResult = inTransaction {
		val order = orders.findByIdempotencyKey(idempotencyKey) ?: throw orderNotFound()
		if (order.customerId != customerId) throw orderNotFound()
		if (order.id != command.orderId) throw paymentOrderMismatch()
		if (order.totalAmount != command.amount) throw paymentAmountMismatch()

		val approved = payments.findAllByOrderIdAndStatus(command.orderId, PaymentStatus.APPROVED)
		if (order.status == OrderStatus.PAID) {
			val existing = approved.singleOrNull() ?: throw paymentStateConflict()
			if (existing.amount != order.totalAmount) throw paymentStateConflict()
			return@inTransaction CreatePaymentResult(existing.toResult(), false)
		}
		if (order.status != OrderStatus.CREATED || approved.isNotEmpty()) throw paymentStateConflict()

		val request = OnlineCardApprovalCommand(command.orderId, order.totalAmount, command.paymentToken)
		val payment = recordAttempt(request)
		CreatePaymentResult(payment.toResult(), true)
	}

	private fun recordAttempt(request: OnlineCardApprovalCommand): Payment {
		val result = gateway.approve(request)
		val now = clock.instant()
		return when (result) {
			is PaymentApprovalResult.Approved -> {
				val payment = payments.save(Payment.approved(
					request.orderId, request.amount, result.providerTransactionId, result.approvedAt, now,
				))
				orderService.markPaid(request.orderId, result.approvedAt)
				payment
			}
			is PaymentApprovalResult.Declined -> payments.save(Payment.failed(
				request.orderId, request.amount, result.failureCode, result.failureMessage, now,
			))
		}
	}

	fun get(customerId: String, paymentId: String): PaymentResult {
		val id = runCatching { UUID.fromString(paymentId) }.getOrNull() ?: throw paymentNotFound()
		if (!id.toString().equals(paymentId, ignoreCase = true)) throw paymentNotFound()
		return inTransaction {
			val payment = payments.findById(id).orElseThrow { paymentNotFound() }
			val order = orders.findById(payment.orderId).orElseThrow { paymentNotFound() }
			if (order.customerId != customerId) throw paymentNotFound()
			payment.toResult()
		}
	}

	/** 커밋 예외까지 경계 밖에서 처리한다. 불확실한 결과는 거절로 저장하거나 재시도하지 않는다. */
	private fun <T : Any> inTransaction(block: () -> T): T = try {
		checkNotNull(transactionTemplate.execute { block() })
	} catch (e: DomainException) {
		throw e
	} catch (e: Exception) {
		throw paymentProcessingError()
	}
}
