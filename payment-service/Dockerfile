ARG JAR_SOURCE=build

FROM eclipse-temurin:21-jdk-alpine AS build
RUN apk add --no-cache libc6-compat
WORKDIR /app
COPY payment-service/gradlew ./
COPY payment-service/gradle ./gradle
COPY payment-service/build.gradle.kts payment-service/settings.gradle.kts ./
COPY payment-service/src ./src
COPY hoppingmall-common /hoppingmall-common
COPY hoppingmall-idempotency /hoppingmall-idempotency
COPY hoppingmall-dlq /hoppingmall-dlq
COPY hoppingmall-outbox /hoppingmall-outbox
COPY hoppingmall-cache /hoppingmall-cache
COPY hoppingmall-proto /hoppingmall-proto
RUN sed -i "s/\r$//" gradlew && chmod +x gradlew && ./gradlew bootJar --no-daemon -x test

FROM scratch AS jar-build
COPY --from=build /app/build/libs/*.jar /app.jar

FROM scratch AS jar-prebuilt
COPY payment-service/build/libs/*.jar /app.jar

FROM jar-${JAR_SOURCE} AS jar

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app
COPY --from=jar /app.jar app.jar
ENV JAVA_OPTS="-Xms256m -Xmx512m"
ENV SPRING_PROFILES_ACTIVE="docker"
EXPOSE 8085
HEALTHCHECK --interval=30s --timeout=3s \
  CMD wget -qO- http://localhost:8085/actuator/health || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
