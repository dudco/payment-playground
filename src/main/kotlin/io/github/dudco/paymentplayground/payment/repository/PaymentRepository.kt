package io.github.dudco.paymentplayground.payment.repository

import io.github.dudco.paymentplayground.payment.domain.Payment
import io.github.dudco.paymentplayground.payment.domain.PaymentStatus
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface PaymentRepository : JpaRepository<Payment, UUID> {
	fun findAllByOrderIdAndStatus(orderId: UUID, status: PaymentStatus): List<Payment>
}
