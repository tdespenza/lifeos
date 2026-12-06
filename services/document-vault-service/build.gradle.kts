import org.gradle.api.tasks.testing.Test

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// Document Vault is being introduced in staged slices; its integration and contract suites arrive
// in later PRs. Keep the named CI tasks green while empty, then run matching suites as they land.
tasks.named<Test>("integrationTest") {
    filter {
        isFailOnNoMatchingTests = false
    }
}

tasks.named<Test>("contractTest") {
    filter {
        isFailOnNoMatchingTests = false
    }
}

val assistantClasses = project(":services:ai-assistant-service").tasks.named<JavaCompile>("compileJava")
    .flatMap { it.destinationDirectory }

dependencies {
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    implementation(project(":contracts:event-contracts"))
    implementation(project(":contracts:grpc-contracts"))
    implementation("io.grpc:grpc-netty-shaded:1.83.1")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    runtimeOnly("org.postgresql:postgresql:42.7.12")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    // The cross-service retrieval fixture needs Assistant classes, without its Flyway migrations
    // or application configuration on Vault's test runtime classpath.
    testImplementation(files(assistantClasses))
    testImplementation("io.grpc:grpc-inprocess:1.83.1")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("com.h2database:h2")
}
