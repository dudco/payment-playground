package io.github.dudco.paymentplayground.payment.repository

import io.github.dudco.paymentplayground.payment.domain.Payment
import io.github.dudco.paymentplayground.payment.domain.PaymentStatus
import org.mockito.Mockito
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.util.ReflectionTestUtils
import java.util.Optional
import java.util.UUID

class InMemoryPaymentRepository : PaymentRepository by Mockito.mock(PaymentRepository::class.java) {
	private val payments = mutableListOf<Payment>()
	val saved: List<Payment> get() = payments.toList()
	var failOnSave = false
	var attempts = 0
		private set

	override fun <S : Payment> save(entity: S): S {
		attempts++
		if (failOnSave) throw DataIntegrityViolationException("저장 실패")
		ReflectionTestUtils.setField(entity, "id", UUID.randomUUID())
		payments.add(entity)
		return entity
	}

	override fun findById(id: UUID): Optional<Payment> = Optional.ofNullable(payments.find { it.id == id })

	override fun findAllByOrderIdAndStatus(orderId: UUID, status: PaymentStatus): List<Payment> =
		payments.filter { it.orderId == orderId && it.status == status }
}
