plugins {
	kotlin("jvm") version "1.9.25"
	kotlin("plugin.spring") version "1.9.25"
	kotlin("plugin.jpa") version "1.9.25"
	id("io.spring.dependency-management") version "1.1.7"
	id("com.github.davidmc24.gradle.plugin.avro") version "1.9.1"
	`java-library`
	`java-test-fixtures`
}

group = "com.hoppingmall"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(21)
	}
}

repositories {
	mavenCentral()
	maven { url = uri("https://packages.confluent.io/maven/") }
}

extra["testcontainers.version"] = "1.21.4"

dependencyManagement {
	imports {
		mavenBom("org.springframework.boot:spring-boot-dependencies:3.5.0")
	}
}

dependencies {
	implementation("org.jetbrains.kotlin:kotlin-stdlib")
	implementation("org.springframework.boot:spring-boot-starter-web")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("net.logstash.logback:logstash-logback-encoder:8.0")
	api("io.micrometer:micrometer-tracing-bridge-otel")
	api("io.opentelemetry:opentelemetry-exporter-otlp")
	api("org.apache.avro:avro:1.11.3")
	api("io.confluent:kafka-avro-serializer:7.6.0") {
		exclude(group = "io.swagger.core.v3", module = "swagger-annotations")
	}
	compileOnly("org.redisson:redisson-spring-boot-starter:4.3.0")
	compileOnly("io.micrometer:micrometer-core")
	compileOnly("org.springframework.kafka:spring-kafka")
	compileOnly("net.devh:grpc-client-spring-boot-starter:3.1.0.RELEASE")
	compileOnly("net.devh:grpc-server-spring-boot-starter:3.1.0.RELEASE")
	compileOnly("org.springframework.boot:spring-boot-actuator-autoconfigure")
	compileOnly("io.opentelemetry.instrumentation:opentelemetry-grpc-1.6:2.12.0-alpha")
	compileOnly("io.github.resilience4j:resilience4j-retry:2.2.0")
	compileOnly("io.grpc:grpc-kotlin-stub:1.4.1")
	compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")

	testFixturesImplementation("org.springframework:spring-context")
	testFixturesImplementation("org.assertj:assertj-core")
	testFixturesImplementation("ch.qos.logback:logback-classic")
	testFixturesImplementation("io.github.resilience4j:resilience4j-spring6:2.2.0")

	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testImplementation("org.mockito.kotlin:mockito-kotlin:5.1.0")
	testImplementation("org.springframework.kafka:spring-kafka")
	testImplementation("net.devh:grpc-client-spring-boot-starter:3.1.0.RELEASE")
	testImplementation("net.devh:grpc-server-spring-boot-starter:3.1.0.RELEASE")
	testImplementation("io.grpc:grpc-kotlin-stub:1.4.1")
	testImplementation("io.opentelemetry.instrumentation:opentelemetry-grpc-1.6:2.12.0-alpha")
	testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")
	testImplementation("org.springframework.boot:spring-boot-starter-actuator")
	testImplementation("org.springframework.boot:spring-boot-starter-validation")
	testImplementation("com.fasterxml.jackson.module:jackson-module-kotlin")
	testImplementation("org.testcontainers:mysql:1.21.4")
	testImplementation("io.micrometer:micrometer-registry-prometheus")
	testRuntimeOnly("com.mysql:mysql-connector-j")
	testRuntimeOnly("org.jetbrains.kotlin:kotlin-reflect")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
	useJUnitPlatform()
	maxHeapSize = "512m"
	jvmArgs("-XX:+ExitOnOutOfMemoryError")
	inputs.files(file("..").listFiles().orEmpty().map { it.resolve("src/main") }.filter { it.isDirectory })
		.withPropertyName("mainSourcesOfEveryModule")
		.withPathSensitivity(PathSensitivity.RELATIVE)
	inputs.files(listOf("../k8s", "../k8s-cd", "../docker-compose.yml", "../docker/grafana").map { file(it) }.filter { it.exists() })
		.withPropertyName("deploymentManifests")
		.withPathSensitivity(PathSensitivity.RELATIVE)
	inputs.file("build.gradle.kts")
		.withPropertyName("everyModuleCheckDefinition")
		.withPathSensitivity(PathSensitivity.RELATIVE)
}

tasks.register<Test>("everyModuleCheck") {
	group = "verification"
	testClassesDirs = sourceSets.test.get().output.classesDirs
	classpath = sourceSets.test.get().runtimeClasspath
	useJUnitPlatform {
		includeTags("every-module")
	}
	filter {
		includeTestsMatching("*")
		isFailOnNoMatchingTests = true
	}
}
