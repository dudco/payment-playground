# 앱 이미지. 이미지 안에서 빌드하지 않고 ./gradlew bootJar 결과만 복사한다.
# JVM 옵션을 여기서 고정해 E2E·성능 측정이 같은 조건으로 돈다(ADR-0009).
FROM eclipse-temurin:21.0.12.1_1-jre

WORKDIR /app
COPY build/libs/app.jar /app/app.jar

EXPOSE 8080
ENTRYPOINT ["java", "-Xms512m", "-Xmx512m", "-XX:+UseG1GC", "-jar", "/app/app.jar"]
