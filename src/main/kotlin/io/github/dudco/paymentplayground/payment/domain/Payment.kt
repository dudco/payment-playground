package io.github.dudco.paymentplayground.payment.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class PaymentStatus { APPROVED, FAILED }
enum class PaymentMethod { ONLINE_CARD }

/** 결과가 확정된 결제 시도 한 건. 거절 뒤 재시도는 새 행으로 남긴다. */
@Entity
@Table(name = "payments")
class Payment private constructor(
	@Column(name = "order_id", nullable = false)
	val orderId: UUID,

	@Column(nullable = false)
	val amount: Long,

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.VARCHAR)
	@Column(nullable = false, length = 20)
	val status: PaymentStatus,

	@Column(name = "provider_transaction_id", length = 64)
	val providerTransactionId: String?,

	@Column(name = "approved_at")
	val approvedAt: Instant?,

	@Column(name = "failure_code", length = 64)
	val failureCode: String?,

	@Column(name = "failure_message")
	val failureMessage: String?,

	now: Instant,
) {
	@Id
	@GeneratedValue(strategy = GenerationType.UUID)
	var id: UUID? = null
		protected set

	@Enumerated(EnumType.STRING)
	@JdbcTypeCode(SqlTypes.VARCHAR)
	@Column(nullable = false, length = 20)
	val method: PaymentMethod = PaymentMethod.ONLINE_CARD

	@Column(name = "created_at", nullable = false)
	val createdAt: Instant = now.truncatedTo(ChronoUnit.MICROS)

	init {
		require(amount >= 0) { "결제 금액은 0 이상이어야 합니다." }
	}

	companion object {
		fun approved(orderId: UUID, amount: Long, providerTransactionId: String, approvedAt: Instant, now: Instant): Payment {
			require(providerTransactionId.isNotBlank())
			return Payment(
				orderId, amount, PaymentStatus.APPROVED, providerTransactionId,
				approvedAt.truncatedTo(ChronoUnit.MICROS), null, null, now,
			)
		}

		fun failed(orderId: UUID, amount: Long, failureCode: String, failureMessage: String, now: Instant): Payment {
			require(failureCode.isNotBlank() && failureMessage.isNotBlank())
			return Payment(orderId, amount, PaymentStatus.FAILED, null, null, failureCode, failureMessage, now)
		}
	}
}
