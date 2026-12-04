plugins {
    `java-library`
}

dependencies {
    api("org.springframework.boot:spring-boot-autoconfigure:4.1.3")
    api("org.springframework.boot:spring-boot-restclient:4.1.3")
    api("org.springframework:spring-web:7.0.11")
    api("io.opentelemetry:opentelemetry-api:1.49.0")

    // The root JUnit BOM is the sole version authority for this plain Java module; the Spring Boot
    // starter contributes test utilities but this module does not apply Boot dependency management.
    testImplementation("org.springframework.boot:spring-boot-starter-test:4.1.3")
    testImplementation("io.opentelemetry:opentelemetry-sdk-trace:1.49.0")
}
