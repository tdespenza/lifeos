import info.solidsoft.gradle.pitest.PitestPluginExtension
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test

plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

// The dashboard fan-out uses Java 25's preview StructuredTaskScope. Keep preview enabled only for
// this service; other modules opt in independently when they actually use a preview API.
val previewFlag = "--enable-preview"

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add(previewFlag)
}

tasks.withType<Test>().configureEach {
    jvmArgs(previewFlag)
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs(previewFlag)
}

extensions.configure<PitestPluginExtension> {
    // PIT launches a separate JVM for coverage and mutation execution.
    jvmArgs.add(previewFlag)
}

// Keep Netty on a single patched line for CVE-2026-75595.
extra["netty.version"] = "4.2.17.Final"

dependencies {
    implementation(project(":contracts:grpc-contracts"))
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-graphql")
    // 25.2 refreshes GraphQL Java's shaded Guava copy to the fixed 33.8.0 line.
    implementation("com.graphql-java:graphql-java:25.2")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    implementation("io.grpc:grpc-netty-shaded:1.83.1")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.grpc:grpc-inprocess:1.83.1")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers")
}
