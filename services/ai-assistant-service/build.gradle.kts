import info.solidsoft.gradle.pitest.PitestPluginExtension

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

extensions.configure<PitestPluginExtension> {
    // The integration suite runs production Flyway DDL. Avoid starting PostgreSQL again for mutation workers.
    excludedTestClasses.add("com.lifeos.assistant.migration.AssistantPostgresAuditMigrationTest")
}

dependencies {
    implementation(project(":contracts:event-contracts"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.kafka:spring-kafka")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation(platform("org.mongodb:mongodb-driver-bom:5.5.2"))
    implementation("org.mongodb:mongodb-driver-sync")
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
