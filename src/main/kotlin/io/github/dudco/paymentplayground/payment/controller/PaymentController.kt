package io.github.dudco.paymentplayground.payment.controller

import io.github.dudco.paymentplayground.customer.CurrentCustomer
import io.github.dudco.paymentplayground.payment.service.PaymentService
import io.github.dudco.paymentplayground.support.InvalidRequestException
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URI

@RestController
@RequestMapping("/payments")
class PaymentController(private val paymentService: PaymentService) {
	@PostMapping
	fun create(
		@CurrentCustomer customerId: String,
		@RequestHeader("Idempotency-Key") idempotencyKey: String,
		@RequestBody request: CreatePaymentRequest,
	): ResponseEntity<PaymentResponse> {
		val key = idempotencyKey.trim()
		if (key.isEmpty()) throw InvalidRequestException("Idempotency-Key 헤더가 비어 있습니다.")

		val result = paymentService.create(customerId, key, request.toCommand())
		val body = PaymentResponse.from(result.payment)
		return if (result.created) {
			ResponseEntity.created(URI.create("/payments/${body.paymentId}")).body(body)
		} else {
			ResponseEntity.ok(body)
		}
	}

	@GetMapping("/{paymentId}")
	fun get(@CurrentCustomer customerId: String, @PathVariable paymentId: String): PaymentResponse =
		PaymentResponse.from(paymentService.get(customerId, paymentId))
}
