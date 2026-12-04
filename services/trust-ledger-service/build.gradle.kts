import org.gradle.api.tasks.testing.Test

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencies {
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    implementation(project(":contracts:trust-ledger"))
    implementation(project(":contracts:event-contracts"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.web3j:core:4.12.2")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    runtimeOnly("org.postgresql:postgresql:42.7.12")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testRuntimeOnly("com.h2database:h2")
}

// Trust Ledger is being introduced in staged slices; its integration and contract suites arrive in
// later PRs. Keep the named CI tasks green while empty, and run matching suites as soon as they land.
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
