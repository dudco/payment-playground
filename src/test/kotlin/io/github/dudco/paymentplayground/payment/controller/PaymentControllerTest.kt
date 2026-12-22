package io.github.dudco.paymentplayground.payment.controller

import io.github.dudco.paymentplayground.customer.CustomerWebConfig
import io.github.dudco.paymentplayground.customer.HeaderCurrentCustomerResolver
import io.github.dudco.paymentplayground.order.domain.orderNotFound
import io.github.dudco.paymentplayground.payment.domain.paymentAmountMismatch
import io.github.dudco.paymentplayground.payment.domain.paymentNotFound
import io.github.dudco.paymentplayground.payment.domain.paymentOrderMismatch
import io.github.dudco.paymentplayground.payment.domain.paymentProcessingError
import io.github.dudco.paymentplayground.payment.domain.paymentStateConflict
import io.github.dudco.paymentplayground.payment.service.CreatePaymentResult
import io.github.dudco.paymentplayground.payment.service.OnlineCardApprovalCommand
import io.github.dudco.paymentplayground.payment.service.PaymentCommand
import io.github.dudco.paymentplayground.payment.service.PaymentResult
import io.github.dudco.paymentplayground.payment.service.PaymentService
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID
import kotlin.test.assertFalse

@WebMvcTest(controllers = [PaymentController::class])
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@Import(CustomerWebConfig::class, HeaderCurrentCustomerResolver::class)
@ExtendWith(OutputCaptureExtension::class)
class PaymentControllerTest(@Autowired private val mockMvc: MockMvc) {
	@MockitoBean
	lateinit var paymentService: PaymentService

	private val orderId = UUID.randomUUID()
	private val paymentId = UUID.randomUUID().toString()
	private val now = Instant.parse("2026-12-22T01:02:03.123456Z")
	private val command = PaymentCommand(orderId, 15000, "ONLINE_CARD", "fake_approve")
	private val approved = PaymentResult(
		paymentId, orderId.toString(), "ONLINE_CARD", "APPROVED", 15000, "tx", now, null, null, now,
	)
	private val approvedJson = """
		{"paymentId":"$paymentId","orderId":"$orderId","method":"ONLINE_CARD","status":"APPROVED",
		 "amount":15000,"providerTransactionId":"tx","approvedAt":"$now",
		 "failureCode":null,"failureMessage":null,"createdAt":"$now"}
	"""

	@Test
	fun `승인과 거절은 새 결제이고 승인 재호출만 기존 결제다`(output: CapturedOutput) {
		`when`(paymentService.create("customer", "key", command))
			.thenReturn(CreatePaymentResult(approved, true), CreatePaymentResult(approved, false))
		pay().andExpect(status().isCreated()).andExpect(header().string("Location", "/payments/$paymentId"))
			.andExpect(content().json(approvedJson, JsonCompareMode.STRICT))
		pay().andExpect(status().isOk()).andExpect(header().doesNotExist("Location"))
			.andExpect(content().json(approvedJson, JsonCompareMode.STRICT))

		val failed = approved.copy(
			status = "FAILED", providerTransactionId = null, approvedAt = null,
			failureCode = "CARD_DECLINED", failureMessage = "카드 승인이 거절되었습니다.",
		)
		`when`(paymentService.create("customer", "key", command.copy(paymentToken = "fake_decline")))
			.thenReturn(CreatePaymentResult(failed, true))
		pay(body().replace("fake_approve", "fake_decline"))
			.andExpect(status().isCreated()).andExpect(header().string("Location", "/payments/$paymentId"))
			.andExpect(content().json("""
				{"paymentId":"$paymentId","orderId":"$orderId","method":"ONLINE_CARD","status":"FAILED",
				 "amount":15000,"providerTransactionId":null,"approvedAt":null,
				 "failureCode":"CARD_DECLINED","failureMessage":"카드 승인이 거절되었습니다.","createdAt":"$now"}
			""", JsonCompareMode.STRICT))
		assertSafe(output.all)
	}

	@Test
	fun `결제 필드가 중복되면 마지막 값이 유효해도 400이다`(output: CapturedOutput) {
		`when`(paymentService.create("customer", "key", command)).thenReturn(CreatePaymentResult(approved, true))
		for (field in listOf(
			""""amount":14999""", """"paymentToken":"bad-marker"""",
			""""method":"invalid"""", """"orderId":"${UUID.randomUUID()}"""",
		)) {
			val raw = "{$field," + body().drop(1)
			val response = pay(raw).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_ERROR")).andReturn().response
			assertSafe(response.contentAsString)
		}
		verifyNoInteractions(paymentService)
		assertSafe(output.all)
	}

	@Test
	fun `금액은 JSON 정수만 허용한다`() {
		for (raw in listOf("null", "-1", "\"15000\"", "15000.0", "15e3", "9223372036854775808", "true")) {
			pay(body(raw)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
		}
		verifyNoInteractions(paymentService)
	}

	@Test
	fun `헤더 누락과 공백 및 잘못된 본문은 승인을 요청하지 않는다`(output: CapturedOutput) {
		for (header in listOf(null, " ")) {
			pay(key = header).andExpect(status().isBadRequest())
			pay(customer = header).andExpect(status().isBadRequest())
		}
		val valid = body()
		val invalid = listOf(
			"", "null", "[]", "{bad-marker", valid.replace(orderId.toString(), "1-1-1-1-1"),
			valid.replace("ONLINE_CARD", "online_card"), valid.replace("fake_approve", "bad-marker"),
			valid.replace("\"fake_approve\"", "null"), valid.replace("\"ONLINE_CARD\"", "1"),
			valid.dropLast(1) + ""","extra":"bad-marker"}""",
		) + listOf("orderId", "amount", "method", "paymentToken").map { field ->
			valid.replace(Regex(""""$field":[^,}]+,?"""), "").replace(",}", "}")
		}
		for (raw in invalid) {
			val response = pay(raw).andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.code").value("VALIDATION_ERROR")).andReturn().response
			assertSafe(response.contentAsString)
		}
		verifyNoInteractions(paymentService)
		assertSafe(output.all)
	}

	@Test
	fun `공백을 제거한 헤더와 0부터 Long 최댓값까지의 금액을 전달한다`() {
		for (amount in listOf(0L, Long.MAX_VALUE)) {
			`when`(paymentService.create("customer", "key", command.copy(amount = amount)))
				.thenReturn(CreatePaymentResult(approved.copy(amount = amount), true))
			pay(body(amount.toString())).andExpect(status().isCreated()).andExpect(jsonPath("$.amount").value(amount))
		}
	}

	@Test
	fun `서비스 오류는 코드와 고정 메시지만 노출한다`(output: CapturedOutput) {
		val cases = listOf(
			404 to orderNotFound(), 409 to paymentOrderMismatch(), 409 to paymentStateConflict(),
			422 to paymentAmountMismatch(), 500 to paymentProcessingError(),
		)
		`when`(paymentService.create("customer", "key", command)).thenThrow(*cases.map { it.second }.toTypedArray())
		for ((http, error) in cases) {
			val response = pay().andExpect(status().`is`(http))
				.andExpect(content().json("""{"code":"${error.code}","message":"${error.message}"}""", JsonCompareMode.STRICT))
				.andReturn().response
			assertSafe(response.contentAsString)
		}
		assertSafe(output.all)
	}

	@Test
	fun `문자열로 출력해도 토큰은 남지 않는다`() {
		assertSafe(CreatePaymentRequest(orderId.toString(), 15000, command.method, command.paymentToken).toString())
		assertSafe(command.toString())
		assertSafe(OnlineCardApprovalCommand(orderId, command.amount, command.paymentToken).toString())
	}

	@Test
	fun `본인 결제 조회에는 고객 헤더만 필요하다`() {
		`when`(paymentService.get("customer", paymentId)).thenReturn(approved)
		mockMvc.perform(get("/payments/$paymentId").header("X-Customer-ID", "customer"))
			.andExpect(status().isOk()).andExpect(header().doesNotExist("Location"))
			.andExpect(content().json(approvedJson, JsonCompareMode.STRICT))
		mockMvc.perform(get("/payments/$paymentId")).andExpect(status().isBadRequest())
	}

	@Test
	fun `없는 결제와 타인 결제 및 잘못된 ID는 같은 404를 돌려준다`() {
		for (id in listOf("bad-id", UUID.randomUUID().toString(), paymentId)) {
			`when`(paymentService.get("other", id)).thenThrow(paymentNotFound())
			mockMvc.perform(get("/payments/$id").header("X-Customer-ID", "other"))
				.andExpect(status().isNotFound())
				.andExpect(content().json(
					"""{"code":"PAYMENT_NOT_FOUND","message":"결제를 찾을 수 없습니다."}""", JsonCompareMode.STRICT,
				))
		}
	}

	private fun assertSafe(text: String) {
		for (value in listOf("fake_approve", "fake_decline", "bad-marker")) assertFalse(text.contains(value))
	}

	private fun body(amount: String = "15000") =
		"""{"orderId":"$orderId","amount":$amount,"method":"ONLINE_CARD","paymentToken":"fake_approve"}"""

	private fun pay(raw: String = body(), customer: String? = " customer ", key: String? = " key ") =
		mockMvc.perform(post("/payments").contentType(MediaType.APPLICATION_JSON).content(raw).apply {
			customer?.let { header("X-Customer-ID", it) }
			key?.let { header("Idempotency-Key", it) }
		})
}
