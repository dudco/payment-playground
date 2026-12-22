package io.github.dudco.paymentplayground.payment.controller

import com.fasterxml.jackson.annotation.JsonCreator
import io.github.dudco.paymentplayground.payment.service.PaymentCommand
import io.github.dudco.paymentplayground.payment.service.PaymentResult
import io.github.dudco.paymentplayground.support.InvalidRequestException
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

data class CreatePaymentRequest(val orderId: String, val amount: Long, val method: String, val paymentToken: String) {
	override fun toString() = "CreatePaymentRequest(orderId=$orderId, amount=$amount, method=$method)"

	fun toCommand(): PaymentCommand {
		val id = runCatching { UUID.fromString(orderId) }.getOrNull()
		if (id == null || !id.toString().equals(orderId, ignoreCase = true)) {
			throw InvalidRequestException("주문 ID 형식이 올바르지 않습니다.")
		}
		return PaymentCommand(id, amount, method, paymentToken)
	}

	companion object {
		private val fields = setOf("orderId", "amount", "method", "paymentToken")

		/** 결제 금액이 문자열이나 실수에서 정수로 자동 변환되기 전에 검사한다. */
		@JvmStatic
		@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
		fun from(body: JsonNode): CreatePaymentRequest {
			require(body.isObject && body.propertyNames().toSet() == fields)
			val amount = body["amount"]
			require(amount.isIntegralNumber && amount.canConvertToLong() && amount.longValue() >= 0)
			fun string(name: String): String {
				require(body[name].isString)
				return body[name].stringValue()
			}
			return CreatePaymentRequest(string("orderId"), amount.longValue(), string("method"), string("paymentToken"))
		}
	}
}

data class PaymentResponse(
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
) {
	companion object {
		fun from(result: PaymentResult) = PaymentResponse(
			result.paymentId, result.orderId, result.method, result.status, result.amount,
			result.providerTransactionId, result.approvedAt, result.failureCode, result.failureMessage, result.createdAt,
		)
	}
}
