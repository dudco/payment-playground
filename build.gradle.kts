import java.util.concurrent.atomic.AtomicLong

plugins {
	kotlin("jvm") version "2.3.21"
	kotlin("plugin.spring") version "2.3.21"
	id("org.springframework.boot") version "4.1.1"
	id("io.spring.dependency-management") version "1.1.7"
	kotlin("plugin.jpa") version "2.3.21"
}

group = "io.github.dudco"
version = "0.0.1-SNAPSHOT"
description = "Payment Playground: order creation and Fake PG MVP"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
}

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	runtimeOnly("io.micrometer:micrometer-registry-prometheus")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-data-redis")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.jetbrains.kotlin:kotlin-reflect")
	implementation("tools.jackson.module:jackson-module-kotlin")
	implementation("org.flywaydb:flyway-mysql")
	implementation("org.flywaydb:flyway-database-postgresql")
	runtimeOnly("com.mysql:mysql-connector-j")
	runtimeOnly("org.postgresql:postgresql")
	testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
	testImplementation("org.springframework.boot:spring-boot-starter-data-redis-test")
	testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
	testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict", "-Xannotation-default-target=param-property")
	}
}

allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

// Dockerfile이 이 이름으로 복사한다.
tasks.bootJar {
	archiveFileName = "app.jar"
}

tasks.withType<Test> {
	useJUnitPlatform()
}

// E2E 테스트: 컨테이너로 띄운 앱에 실제 HTTP 요청을 보낸다. Docker가 필요하므로 check·build에 넣지 않는다.
// 앱 코드(src/main)는 클래스패스에 넣지 않는다(docs/specs/e2e-test.md 3장).
val e2eTest: SourceSet = sourceSets.create("e2eTest")

configurations[e2eTest.implementationConfigurationName].extendsFrom(configurations.testImplementation.get())
configurations[e2eTest.runtimeOnlyConfigurationName].extendsFrom(configurations.testRuntimeOnly.get())

dependencies {
	"e2eTestImplementation"("org.testcontainers:testcontainers")
	"e2eTestImplementation"("io.lettuce:lettuce-core")
	"e2eTestImplementation"("tools.jackson.module:jackson-module-kotlin")
	"e2eTestRuntimeOnly"("com.mysql:mysql-connector-j")
	"e2eTestRuntimeOnly"("org.postgresql:postgresql")
}

// 두 DB 스택에서 같은 E2E를 돌린다. 한쪽이 실패해도 다른 쪽을 돌리고, 결과는 e2eTest가 모아 실패로 끝낸다.
val e2eFailures = AtomicLong()

fun registerE2eTest(name: String, db: String) = tasks.register<Test>(name) {
	description = "E2E 테스트를 $db 스택으로 실행한다. Docker가 필요하다."
	group = "verification"
	testClassesDirs = e2eTest.output.classesDirs
	classpath = e2eTest.runtimeClasspath
	dependsOn(tasks.bootJar)
	shouldRunAfter(tasks.test)
	// 결과가 Docker 안의 앱·DB 상태에 달려 있으므로 매번 실행한다. 지난 결과(실패 포함)를 재사용하면 거짓 성공이 된다.
	doNotTrackState("E2E 결과는 Docker로 띄운 스택에 달려 있다")
	inputs.files(tasks.bootJar)
	inputs.files("compose.yaml", "Dockerfile", ".dockerignore")
	systemProperty("e2e.db", db)
	systemProperty("e2e.projectDir", rootDir.absolutePath)
	systemProperty(
		"junit.jupiter.displayname.generator.default",
		"io.github.dudco.paymentplayground.e2e.E2eDisplayNameGenerator",
	)
	// 단독 실행이면 실패 시 바로 빌드를 실패시킨다. e2eTest로 두 DB를 함께 돌릴 때만 실패를 모아 끝에서 판정한다.
	gradle.taskGraph.whenReady { ignoreFailures = hasTask(":e2eTest") }
	addTestListener(object : TestListener {
		override fun beforeSuite(suite: TestDescriptor) = Unit
		override fun beforeTest(testDescriptor: TestDescriptor) = Unit
		override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit
		override fun afterSuite(suite: TestDescriptor, result: TestResult) {
			if (suite.parent == null) e2eFailures.addAndGet(result.failedTestCount)
		}
	})
}

val e2eTestMysql = registerE2eTest("e2eTestMysql", "mysql")
val e2eTestPostgresql = registerE2eTest("e2eTestPostgresql", "postgresql")
e2eTestPostgresql.configure { mustRunAfter(e2eTestMysql) }

tasks.register("e2eTest") {
	description = "E2E 테스트를 MySQL·PostgreSQL 두 스택으로 차례로 실행한다. Docker가 필요하다."
	group = "verification"
	dependsOn(e2eTestMysql, e2eTestPostgresql)
	doLast {
		val failures = e2eFailures.get()
		if (failures > 0) throw GradleException("E2E 실패 ${failures}건. build/reports/tests/e2eTest*/index.html을 확인한다.")
	}
}
