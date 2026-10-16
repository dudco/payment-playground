package io.github.dudco.paymentplayground.order.controller

import io.github.dudco.paymentplayground.customer.CustomerWebConfig
import io.github.dudco.paymentplayground.customer.HeaderCurrentCustomerResolver
import io.github.dudco.paymentplayground.order.ORDER_TEST_NOW
import io.github.dudco.paymentplayground.order.domain.OrderStatus
import io.github.dudco.paymentplayground.order.domain.cartNotFound
import io.github.dudco.paymentplayground.order.domain.idempotencyKeyMismatch
import io.github.dudco.paymentplayground.order.domain.orderNotFound
import io.github.dudco.paymentplayground.order.service.OrderLineResult
import io.github.dudco.paymentplayground.order.service.OrderResult
import io.github.dudco.paymentplayground.order.service.OrderService
import io.github.dudco.paymentplayground.order.service.PlaceOrderResult
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** 주문 웹 계층 테스트. 서비스는 목으로 바꾸고, 서비스가 돌려준 결과나 예외가 HTTP로 어떻게 나가는지만 본다. */
@WebMvcTest(controllers = [OrderController::class])
@Import(CustomerWebConfig::class, HeaderCurrentCustomerResolver::class)
class OrderControllerTest(@Autowired private val mockMvc: MockMvc) {

	@MockitoBean
	lateinit var orderService: OrderService

	@Test
	fun `주문을 만들면 201, Location, 주문 본문을 반환한다`() {
		`when`(orderService.place("customer-001", "key-1")).thenReturn(PlaceOrderResult(ORDER, created = true))

		place("key-1")
			.andExpect(status().isCreated())
			.andExpect(header().string("Location", "/orders/$ORDER_ID"))
			.andExpect(jsonPath("$.orderId").value(ORDER_ID))
			.andExpect(jsonPath("$.customerId").value("customer-001"))
			.andExpect(jsonPath("$.idempotencyKey").value("key-1"))
			.andExpect(jsonPath("$.status").value("CREATED"))
			.andExpect(jsonPath("$.lines[0].productId").value("americano"))
			.andExpect(jsonPath("$.lines[0].productName").value("아메리카노"))
			.andExpect(jsonPath("$.lines[0].unitPrice").value(4500))
			.andExpect(jsonPath("$.lines[0].quantity").value(2))
			.andExpect(jsonPath("$.lines[0].lineAmount").value(9000))
			.andExpect(jsonPath("$.lines[1].productId").value("cake"))
			.andExpect(jsonPath("$.totalAmount").value(15000))
			.andExpect(jsonPath("$.createdAt").value("2026-10-14T03:10:00Z"))
	}

	@Test
	fun `같은 키 재호출은 200과 같은 주문을 반환한다`() {
		`when`(orderService.place("customer-001", "key-1")).thenReturn(PlaceOrderResult(ORDER, created = false))

		place("key-1")
			.andExpect(status().isOk())
			.andExpect(header().doesNotExist("Location"))
			.andExpect(jsonPath("$.orderId").value(ORDER_ID))
	}

	@Test
	fun `멱등키 앞뒤 공백은 제거한다`() {
		`when`(orderService.place("customer-001", "key-1")).thenReturn(PlaceOrderResult(ORDER, created = true))

		place(" key-1 ")
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.idempotencyKey").value("key-1"))
		verify(orderService).place("customer-001", "key-1")
	}

	@Test
	fun `요청 본문은 무시하고 장바구니로 주문한다`() {
		`when`(orderService.place("customer-001", "key-1")).thenReturn(PlaceOrderResult(ORDER, created = true))

		place("key-1", body = """{"lines":[{"productId":"cookie","quantity":5}]}""")
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.lines[*].productId").value(contains("americano", "cake")))
		verify(orderService).place("customer-001", "key-1")
	}

	@Test
	fun `헤더가 없거나 비면 400 VALIDATION_ERROR다`() {
		listOf(
			place(null),
			place("   "),
			place("key-1", customerId = null),
		).forEach {
			it.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
		}
		verifyNoInteractions(orderService)
	}

	@Test
	fun `장바구니가 없으면 404 CART_NOT_FOUND다`() {
		`when`(orderService.place("customer-001", "key-1")).thenThrow(cartNotFound())

		place("key-1")
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("CART_NOT_FOUND"))
	}

	@Test
	fun `키가 다르면 409 IDEMPOTENCY_KEY_MISMATCH이고 메시지에 키가 없다`() {
		`when`(orderService.place("customer-001", "key-2")).thenThrow(idempotencyKeyMismatch())

		place("key-2")
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_MISMATCH"))
			.andExpect(content().string(not(containsString("key-2"))))
	}

	@Test
	fun `본인 주문을 조회한다`() {
		`when`(orderService.get("customer-001", ORDER_ID)).thenReturn(ORDER)

		get(ORDER_ID)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.orderId").value(ORDER_ID))
			.andExpect(jsonPath("$.totalAmount").value(15000))
			.andExpect(jsonPath("$.lines.length()").value(2))
	}

	@Test
	fun `다른 고객의 주문이나 없는 주문은 404 ORDER_NOT_FOUND다`() {
		`when`(orderService.get("customer-002", ORDER_ID)).thenThrow(orderNotFound())
		`when`(orderService.get("customer-001", "not-a-uuid")).thenThrow(orderNotFound())

		get(ORDER_ID, "customer-002")
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"))
		get("not-a-uuid")
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"))
	}

	private fun place(key: String?, customerId: String? = "customer-001", body: String? = null): ResultActions =
		mockMvc.perform(
			post("/orders").apply {
				customerId?.let { header("X-Customer-ID", it) }
				key?.let { header("Idempotency-Key", it) }
				body?.let { contentType(MediaType.APPLICATION_JSON).content(it) }
			},
		)

	private fun get(orderId: String, customerId: String = "customer-001"): ResultActions =
		mockMvc.perform(MockMvcRequestBuilders.get("/orders/$orderId").header("X-Customer-ID", customerId))

	private companion object {
		const val ORDER_ID = "0b8f6a3e-5d2c-4a7b-9e1f-2c3d4e5f6a7b"

		val ORDER = OrderResult(
			orderId = ORDER_ID,
			customerId = "customer-001",
			idempotencyKey = "key-1",
			status = OrderStatus.CREATED,
			lines = listOf(
				OrderLineResult("americano", "아메리카노", 4500, 2, 9000),
				OrderLineResult("cake", "케이크", 6000, 1, 6000),
			),
			totalAmount = 15000,
			createdAt = ORDER_TEST_NOW,
		)
	}
}
