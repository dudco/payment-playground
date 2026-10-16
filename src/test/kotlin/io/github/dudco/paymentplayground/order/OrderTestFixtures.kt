package io.github.dudco.paymentplayground.order

import io.github.dudco.paymentplayground.cart.domain.Cart
import io.github.dudco.paymentplayground.cart.repository.InMemoryCartRepository
import java.time.Instant

val ORDER_TEST_NOW: Instant = Instant.parse("2026-10-14T03:10:00Z")

fun InMemoryCartRepository.saveDefaultCart(customerId: String = "customer-001", key: String = "key-1") {
	save(Cart.create(customerId, key, mapOf("americano" to 2, "cake" to 1), ORDER_TEST_NOW))
}
