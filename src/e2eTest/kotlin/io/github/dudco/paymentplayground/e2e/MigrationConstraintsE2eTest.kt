package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import kotlin.test.assertFailsWith

/**
 * 마이그레이션이 만든 제약이 그 DB에서 실제로 동작하는지 앱을 거치지 않고 JDBC로 직접 확인한다 (E2E 명세 5장 E4·E8).
 *
 * 경우마다 새 트랜잭션에서 실행하고 항상 롤백해 행을 남기지 않는다. PostgreSQL은 문장이 실패하면 그 트랜잭션의
 * 다음 문장도 실패하므로, 실패를 기대하는 문장은 항상 블록의 마지막에 둔다. 같은 블록의 정상 행(대조군)이
 * 저장되는 것을 먼저 확인해, 실패가 제약 때문이지 SQL 오류 때문이 아님을 보인다.
 */
@ExtendWith(AppLogsOnFailure::class)
class MigrationConstraintsE2eTest {
	private val db = E2eStack.db

	@Test
	fun `E4 같은 멱등키 주문은 두 번 저장할 수 없다`() = inRollback { c ->
		val key = "e2e-${UUID.randomUUID()}"
		c.insertOrder(key)

		assertFailsWith<SQLException> { c.insertOrder(key) }
	}

	@Test
	fun `E4 수량은 1 이상 99 이하다`() {
		listOf(0, 100).forEach { quantity ->
			inRollback { c ->
				val orderId = c.insertOrder()
				c.insertLine(orderId, "min", unitPrice = 1000, quantity = 1, lineAmount = 1000)
				c.insertLine(orderId, "max", unitPrice = 1000, quantity = 99, lineAmount = 99000)

				assertFailsWith<SQLException>("quantity $quantity") {
					c.insertLine(orderId, "out", unitPrice = 1000, quantity = quantity, lineAmount = 1000L * quantity)
				}
			}
		}
	}

	@Test
	fun `E4 라인 금액은 단가 곱하기 수량이다`() = inRollback { c ->
		val orderId = c.insertOrder()
		c.insertLine(orderId, "ok", unitPrice = 4500, quantity = 2, lineAmount = 9000)

		assertFailsWith<SQLException> { c.insertLine(orderId, "bad", unitPrice = 4500, quantity = 2, lineAmount = 9001) }
	}

	@Test
	fun `E4 라인은 있는 주문만 가리킨다`() = inRollback { c ->
		val orderId = c.insertOrder()
		c.insertLine(orderId, "ok", unitPrice = 4500, quantity = 1, lineAmount = 4500)

		assertFailsWith<SQLException> {
			c.insertLine(UUID.randomUUID().toString(), "orphan", unitPrice = 4500, quantity = 1, lineAmount = 4500)
		}
	}

	@Test
	fun `E4 주문 상태는 허용한 값만 저장된다`() = inRollback { c ->
		c.insertOrder(status = "CREATED")
		c.insertOrder(status = "PAID")

		assertFailsWith<SQLException> { c.insertOrder(status = "UNKNOWN") }
	}

	@Test
	fun `E4 소문자 주문 상태는 저장할 수 없다`() = inRollback { c ->
		c.insertOrder(status = "CREATED")

		assertFailsWith<SQLException> { c.insertOrder(status = "created") }
	}

	@Test
	fun `E4 대소문자만 다른 멱등키는 다른 키다`() = inRollback { c ->
		val suffix = UUID.randomUUID()
		c.insertOrder("E2E-Key-$suffix")
		c.insertOrder("e2e-key-$suffix")
	}

	@Test
	fun `E8 같은 주문에 여러 거절을 남기고 중복 거래는 차단한다`() = inRollback { c ->
		val id = c.insertOrder()
		repeat(2) { c.insertPayment(id, "FAILED", null) }
		c.insertPayment(id, "APPROVED", "pg-1")
		val other = c.insertOrder()
		assertFailsWith<SQLException> { c.insertPayment(other, "APPROVED", "pg-1") }
	}

	@Test
	fun `E8 거래 ID는 대소문자를 구분한다`() = inRollback { c ->
		c.insertPayment(c.insertOrder(), "APPROVED", "pg-A")
		c.insertPayment(c.insertOrder(), "APPROVED", "pg-a")
	}

	@Test
	fun `E8 결제는 존재하는 주문만 참조한다`() = inRollback { c ->
		c.insertPayment(c.insertOrder(), "FAILED", null)
		assertFailsWith<SQLException> { c.insertPayment(UUID.randomUUID().toString(), "FAILED", null) }
	}

	@Test
	fun `E8 탭과 줄바꿈만 있는 거래 ID나 거절 정보는 저장할 수 없다`() {
		assertInvalidChange("APPROVED", "provider_transaction_id = '\t'")
		assertInvalidChange("FAILED", "failure_code = ' \t'")
		assertInvalidChange("FAILED", "failure_message = '\n\t '")
	}

	@Test
	fun `E8 수단과 금액 및 승인 결과의 필드 조합을 강제한다`() {
		listOf(
			"method = 'POINT'", "method = 'online_card'", "status = 'approved'", "status = 'UNKNOWN'",
			"amount = -1", "provider_transaction_id = NULL", "provider_transaction_id = '  '",
			"approved_at = NULL", "failure_code = 'DECLINED'", "failure_message = '거절'",
		).forEach { assertInvalidChange("APPROVED", it) }
		listOf(
			"status = 'failed'", "failure_code = NULL", "failure_message = NULL",
			"failure_code = ' '", "failure_message = ' '", "provider_transaction_id = 'unexpected'",
			"approved_at = ${db.now()}",
		).forEach { assertInvalidChange("FAILED", it) }
	}

	/** 테스트가 정한 한 열만 변경해 어느 제약이 동작하는지 확인한다. */
	private fun assertInvalidChange(status: String, assignment: String) = inRollback { c ->
		val orderId = c.insertOrder()
		c.insertPayment(orderId, status, if (status == "APPROVED") "pg-2" else null)
		c.prepareStatement("UPDATE payments SET $assignment WHERE order_id = ${db.uuidParam()}").use { ps ->
			ps.setString(1, orderId)
			assertFailsWith<SQLException>(assignment) { ps.executeUpdate() }
		}
	}

	private fun Connection.insertPayment(orderId: String, status: String, transactionId: String?, amount: Long = 0L) {
		val approved = status == "APPROVED"
		val approvedAt = if (approved) db.now() else "NULL"
		prepareStatement(
			"INSERT INTO payments (id, order_id, method, status, amount, provider_transaction_id, approved_at, " +
				"failure_code, failure_message, created_at) VALUES (${db.newUuid()}, ${db.uuidParam()}, " +
				"'ONLINE_CARD', ?, ?, ?, $approvedAt, ?, ?, ${db.now()})",
		).use { ps ->
			ps.setString(1, orderId)
			ps.setString(2, status)
			ps.setLong(3, amount)
			ps.setString(4, transactionId)
			ps.setString(5, if (approved) null else "CARD_DECLINED")
			ps.setString(6, if (approved) null else "거절")
			ps.executeUpdate()
		}
	}

	private fun inRollback(block: (Connection) -> Unit) = E2eStack.jdbc { c ->
		c.autoCommit = false
		try {
			block(c)
		} finally {
			c.rollback()
		}
	}

	/** 주문 한 행을 넣고 그 ID(UUID 문자열)를 돌려준다. */
	private fun Connection.insertOrder(key: String = "e2e-${UUID.randomUUID()}", status: String = "CREATED"): String {
		val id = UUID.randomUUID().toString()
		prepareStatement(
			"INSERT INTO orders (id, idempotency_key, customer_id, status, total_amount, created_at, updated_at) " +
				"VALUES (${db.uuidParam()}, ?, 'e2e-constraints', ?, 0, ${db.now()}, ${db.now()})",
		).use { ps ->
			ps.setString(1, id)
			ps.setString(2, key)
			ps.setString(3, status)
			ps.executeUpdate()
		}
		return id
	}

	private fun Connection.insertLine(orderId: String, productId: String, unitPrice: Long, quantity: Int, lineAmount: Long) {
		prepareStatement(
			"INSERT INTO order_lines (id, order_id, product_id, product_name, unit_price, quantity, line_amount) " +
				"VALUES (${db.newUuid()}, ${db.uuidParam()}, ?, '상품', ?, ?, ?)",
		).use { ps ->
			ps.setString(1, orderId)
			ps.setString(2, productId)
			ps.setLong(3, unitPrice)
			ps.setInt(4, quantity)
			ps.setLong(5, lineAmount)
			ps.executeUpdate()
		}
	}
}
