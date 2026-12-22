package io.github.dudco.paymentplayground.payment.service

import java.time.Instant
import java.util.UUID

fun interface OnlineCardPaymentGateway {
	fun approve(command: OnlineCardApprovalCommand): PaymentApprovalResult
}

/** 현재 온라인 카드 요청에 허용하는 가상 토큰. */
internal fun isFakePaymentToken(token: String) = token == "fake_approve" || token == "fake_decline"

data class OnlineCardApprovalCommand(val orderId: UUID, val amount: Long, val paymentToken: String) {
	override fun toString() = "OnlineCardApprovalCommand(orderId=$orderId, amount=$amount)"
}

/** 응답이 불확실한 예외는 명시적인 거절과 구분한다. */
sealed interface PaymentApprovalResult {
	data class Approved(val providerTransactionId: String, val approvedAt: Instant) : PaymentApprovalResult
	data class Declined(val failureCode: String, val failureMessage: String) : PaymentApprovalResult
}
