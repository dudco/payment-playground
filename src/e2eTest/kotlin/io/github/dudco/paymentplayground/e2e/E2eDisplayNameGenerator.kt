package io.github.dudco.paymentplayground.e2e

import org.junit.jupiter.api.DisplayNameGenerator
import java.lang.reflect.Method

/** 테스트 보고서에서 어느 DB 스택의 결과인지 보이도록 표시 이름 앞에 `[mysql]`·`[postgresql]`을 붙인다. */
class E2eDisplayNameGenerator : DisplayNameGenerator.Standard() {
	private val prefix = "[${System.getProperty("e2e.db")}] "

	override fun generateDisplayNameForClass(testClass: Class<*>): String =
		prefix + super.generateDisplayNameForClass(testClass)

	override fun generateDisplayNameForMethod(
		enclosingInstanceTypes: List<Class<*>>,
		testClass: Class<*>,
		testMethod: Method,
	): String = prefix + super.generateDisplayNameForMethod(enclosingInstanceTypes, testClass, testMethod)
}
