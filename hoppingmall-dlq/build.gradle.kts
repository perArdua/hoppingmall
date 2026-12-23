plugins {
	kotlin("jvm") version "1.9.25"
	kotlin("plugin.spring") version "1.9.25"
	kotlin("plugin.jpa") version "1.9.25"
	id("io.spring.dependency-management") version "1.1.7"
	`java-library`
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
	implementation("com.hoppingmall:hoppingmall-common:0.0.1-SNAPSHOT")
	implementation("org.jetbrains.kotlin:kotlin-stdlib")
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")
	implementation("org.springframework.boot:spring-boot-starter-web")
	compileOnly("org.springframework.kafka:spring-kafka")
	compileOnly("io.micrometer:micrometer-core")
	compileOnly("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.8")
	implementation("software.amazon.awssdk:s3:2.31.9")

	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testImplementation("io.micrometer:micrometer-core")
	testImplementation("io.micrometer:micrometer-registry-prometheus")
	testImplementation("org.springframework.kafka:spring-kafka")
	testImplementation("org.mockito.kotlin:mockito-kotlin:5.1.0")
	testImplementation("org.jetbrains.kotlin:kotlin-reflect")
	testImplementation("org.testcontainers:mysql:1.21.4")
	testRuntimeOnly("com.h2database:h2")
	testRuntimeOnly("com.mysql:mysql-connector-j")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
	useJUnitPlatform()
	inputs.files(fileTree("../docker/grafana"))
		.withPropertyName("grafanaQueries")
		.withPathSensitivity(PathSensitivity.RELATIVE)
}
