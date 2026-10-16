package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.TestWatcher

/** 테스트가 실패하면 앱 컨테이너 로그를 표준 오류에 남긴다. 스택이 뜨지 못한 경우에도 테스트 실패 원인을 가리지 않는다. */
class AppLogsOnFailure : TestWatcher {
	override fun testFailed(context: ExtensionContext, cause: Throwable?) {
		val logs = runCatching { E2eStack.appLogs() }.getOrElse { "(앱 로그를 읽지 못했습니다: $it)" }
		System.err.println("===== ${context.displayName} 실패, 앱 컨테이너 로그 =====\n$logs\n===== 로그 끝 =====")
	}
}
