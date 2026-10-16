package io.github.dudco.paymentplayground.order.repository

import io.github.dudco.paymentplayground.order.domain.Order
import org.mockito.Mockito
import org.springframework.test.util.ReflectionTestUtils
import java.util.Optional
import java.util.UUID

/**
 * 메모리 리스트로 동작하는 테스트용 주문 저장소. `@Component`를 붙이지 않는다.
 *
 * 주문 서비스가 쓰는 [save], [findById], [findByIdempotencyKey]만 구현하고, 나머지 `JpaRepository` 메서드는
 * Mockito 목에 맡긴다(호출하면 기본값을 돌려준다).
 */
class InMemoryOrderRepository : OrderRepository by Mockito.mock(OrderRepository::class.java) {
	private val orders = mutableListOf<Order>()

	/** 지금까지 저장된 주문. 저장한 순서대로다. */
	val saved: List<Order> get() = orders.toList()

	override fun <S : Order> save(entity: S): S {
		if (entity.id == null) ReflectionTestUtils.setField(entity, "id", UUID.randomUUID())
		orders.removeIf { it.id == entity.id }
		orders += entity
		return entity
	}

	override fun findById(id: UUID): Optional<Order> = Optional.ofNullable(orders.firstOrNull { it.id == id })

	override fun findByIdempotencyKey(idempotencyKey: String): Order? =
		orders.firstOrNull { it.idempotencyKey == idempotencyKey }

	fun clear() = orders.clear()
}
