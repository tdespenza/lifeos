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

dependencies {
    implementation(project(":contracts:document-embedding"))
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    implementation(project(":contracts:event-contracts"))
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

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testRuntimeOnly("com.h2database:h2")
}
