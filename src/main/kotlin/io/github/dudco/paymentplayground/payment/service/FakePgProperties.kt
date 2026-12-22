package io.github.dudco.paymentplayground.payment.service

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("payment-playground.fake-pg")
data class FakePgProperties(val delay: Duration = Duration.ZERO) {
	init {
		require(!delay.isNegative) { "Fake PG 지연은 음수일 수 없습니다." }
	}
}
