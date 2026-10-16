package io.github.dudco.paymentplayground.order.repository

import io.github.dudco.paymentplayground.order.domain.Order
import org.springframework.data.jpa.repository.JpaRepository
import java.util.UUID

interface OrderRepository : JpaRepository<Order, UUID> {
	fun findByIdempotencyKey(idempotencyKey: String): Order?
}
