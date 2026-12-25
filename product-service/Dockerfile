ARG JAR_SOURCE=build

FROM eclipse-temurin:21-jdk-alpine AS build
RUN apk add --no-cache libc6-compat
WORKDIR /app
COPY product-service/gradlew ./
COPY product-service/gradle ./gradle
COPY product-service/build.gradle.kts product-service/settings.gradle.kts ./
COPY product-service/src ./src
COPY hoppingmall-common /hoppingmall-common
COPY hoppingmall-idempotency /hoppingmall-idempotency
COPY hoppingmall-cache /hoppingmall-cache
COPY hoppingmall-dlq /hoppingmall-dlq
COPY hoppingmall-proto /hoppingmall-proto
RUN sed -i "s/\r$//" gradlew && chmod +x gradlew && ./gradlew bootJar --no-daemon -x test

FROM scratch AS jar-build
COPY --from=build /app/build/libs/*.jar /app.jar

FROM scratch AS jar-prebuilt
COPY product-service/build/libs/*.jar /app.jar

FROM jar-${JAR_SOURCE} AS jar

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app
COPY --from=jar /app.jar app.jar
ENV JAVA_OPTS="-Xms256m -Xmx512m"
ENV SPRING_PROFILES_ACTIVE="docker"
EXPOSE 8083
HEALTHCHECK --interval=30s --timeout=3s \
  CMD wget -qO- http://localhost:8083/actuator/health || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
