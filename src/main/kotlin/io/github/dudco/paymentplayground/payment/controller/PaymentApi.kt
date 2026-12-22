package io.github.dudco.paymentplayground.payment.controller

import io.github.dudco.paymentplayground.payment.service.PaymentCommand
import io.github.dudco.paymentplayground.payment.service.PaymentResult
import io.github.dudco.paymentplayground.support.InvalidRequestException
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

@JsonDeserialize(using = CreatePaymentRequestDeserializer::class)
data class CreatePaymentRequest(val orderId: String, val amount: Long, val method: String, val paymentToken: String) {
	override fun toString() = "CreatePaymentRequest(orderId=$orderId, amount=$amount, method=$method)"

	fun toCommand(): PaymentCommand {
		val id = runCatching { UUID.fromString(orderId) }.getOrNull()
		if (id == null || !id.toString().equals(orderId, ignoreCase = true)) {
			throw InvalidRequestException("주문 ID 형식이 올바르지 않습니다.")
		}
		return PaymentCommand(id, amount, method, paymentToken)
	}
}

/** 트리를 만들 때 중복 필드를 거절하고, 문자열이나 실수가 정수로 변환되기 전에 검사한다. */
class CreatePaymentRequestDeserializer : ValueDeserializer<CreatePaymentRequest>() {
	private val fields = setOf("orderId", "amount", "method", "paymentToken")
	private val reader = JsonMapper.builder().build().reader()
		.with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)

	override fun deserialize(parser: JsonParser, context: DeserializationContext): CreatePaymentRequest {
		val body = reader.readTree(parser)
		if (!body.isObject || body.propertyNames().toSet() != fields ||
			!body["orderId"].isString || !body["method"].isString || !body["paymentToken"].isString
		) {
			return context.reportInputMismatch(this, "결제 요청 필드가 올바르지 않습니다.")
		}
		val amount = body["amount"]
		if (!amount.isIntegralNumber || !amount.canConvertToLong() || amount.longValue() < 0) {
			return context.reportInputMismatch(this, "결제 금액이 올바르지 않습니다.")
		}
		return CreatePaymentRequest(
			body["orderId"].stringValue(), amount.longValue(), body["method"].stringValue(), body["paymentToken"].stringValue(),
		)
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
