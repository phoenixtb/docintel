plugins {
    kotlin("jvm") version "1.9.25"
    kotlin("plugin.spring") version "1.9.25"
    kotlin("plugin.jpa") version "1.9.25"
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
    jacoco
}

group = "com.docintel"
version = "0.1.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

// Spring Boot 3.5.16 is the last release of its line: the versions it manages no longer follow
// upstream security fixes. These properties replace the managed version with the current patch
// release of the same line (docs/versions.md); the vulnerability gate says when one is behind.
extra["tomcat.version"] = "10.1.63"
extra["netty.version"] = "4.1.142.Final"
extra["jackson-bom.version"] = "2.21.10"
extra["postgresql.version"] = "42.7.15"
extra["httpcore5.version"] = "5.4.4"
extra["httpclient5.version"] = "5.6.6"

dependencies {
    // Spring Boot
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    
    // Database
    runtimeOnly("org.postgresql:postgresql")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")

    // Redis Streams message bus
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    
    // S3-compatible object storage (VersityGW locally; any S3 in production)
    implementation(platform("software.amazon.awssdk:bom:2.55.11"))
    implementation("software.amazon.awssdk:s3") {
        // Sync client only — the async Netty transport is never used.
        exclude(group = "software.amazon.awssdk", module = "netty-nio-client")
    }
    implementation("software.amazon.awssdk:apache-client")
    
    // Kotlin
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    
    // HTTP Client (for RAG Service communication)
    implementation("org.springframework.boot:spring-boot-starter-webflux")

    // Tenant id rule, identity-token verifier, service-token signer and verifier: the module
    // every Kotlin service shares (lib/docintel-identity-kotlin, an included build).
    implementation("com.docintel:docintel-identity")

    // OpenAPI spec generation (exported + merged into docs/api/openapi.json — see scripts/generate-openapi.sh)
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.9")

    // Observability
    implementation("io.micrometer:micrometer-registry-prometheus")
    // Traces: Micrometer's observations as OpenTelemetry spans, exported by OTLP/HTTP.
    // Versions from the Boot BOM.
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    
    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Dependency rules checked on the compiled classes (ArchitectureTest).
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    
    // Testcontainers
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:junit-jupiter:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    
    // MockK for Kotlin mocking
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("com.ninja-squad:springmockk:4.0.2")
    
    // Coroutines test support
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

allOpen {
    annotation("jakarta.persistence.Entity")
    annotation("jakarta.persistence.MappedSuperclass")
    annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
    useJUnitPlatform()
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}
