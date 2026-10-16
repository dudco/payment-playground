package io.github.dudco.paymentplayground.support

import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus

/**
 * 실제 트랜잭션 없이 `TransactionTemplate`의 콜백만 실행하는 테스트용 관리자.
 * 롤백 동작은 흉내 내지 않으므로, 롤백 여부가 결과를 바꾸는 테스트에는 쓰지 않는다.
 */
class NoOpTransactionManager : PlatformTransactionManager {
	override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()

	override fun commit(status: TransactionStatus) = Unit

	override fun rollback(status: TransactionStatus) = Unit
}
