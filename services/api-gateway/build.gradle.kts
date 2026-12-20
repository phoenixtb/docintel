plugins {
    kotlin("jvm") version "1.9.25"
    kotlin("plugin.spring") version "1.9.25"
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
extra["netty.version"] = "4.1.142.Final"
extra["jackson-bom.version"] = "2.21.10"

dependencies {
    // Tenant id rule, identity-token verifier, service-token signer and verifier: the module
    // every Kotlin service shares (lib/docintel-identity-kotlin, an included build).
    implementation("com.docintel:docintel-identity")

    constraints {
        // Not managed by Spring Boot; arrives through spring-cloud-starter. Same reason as the
        // version properties above.
        implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    }

    // Spring Boot
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.cloud:spring-cloud-starter-gateway")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    // Browser session (ADR-0011): the gateway is the OIDC client and keeps the tokens in a
    // session stored in Redis. Versions from the Boot BOM.
    implementation("org.springframework.boot:spring-boot-starter-oauth2-client")
    implementation("org.springframework.session:spring-session-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-data-redis-reactive")
    
    // Kotlin
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("io.projectreactor.kotlin:reactor-kotlin-extensions")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    
    // Caffeine — in-process cache for JWT decode results and OPA decisions
    implementation("com.github.ben-manes.caffeine:caffeine")

    // Resilience4j — circuit breakers on OPA and downstream calls
    implementation("io.github.resilience4j:resilience4j-spring-boot3:2.2.0")
    implementation("io.github.resilience4j:resilience4j-reactor:2.2.0")
    implementation("org.springframework.boot:spring-boot-starter-aop")

    // Observability
    implementation("io.micrometer:micrometer-registry-prometheus")
    // Traces: Micrometer's observations as OpenTelemetry spans, exported by OTLP/HTTP.
    // Versions from the Boot BOM.
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")
    // Carries the request, tenant and user ids from the Reactor context into the logging MDC
    // (logging/LogContext.kt). Version from the Boot BOM.
    implementation("io.micrometer:context-propagation")
    
    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Dependency rules checked on the compiled classes (ArchitectureTest).
    testImplementation("com.tngtech.archunit:archunit-junit5:1.4.1")
    
    // MockK for Kotlin mocking
    testImplementation("io.mockk:mockk:1.13.13")
    testImplementation("com.ninja-squad:springmockk:4.0.2")
    
    // WireMock for mocking downstream services, OPA and the IdP's JWKS endpoint
    testImplementation("org.wiremock:wiremock-standalone:3.5.4")

    // Real Redis for the quota filter and /health (same version as the sibling services)
    testImplementation("org.testcontainers:testcontainers:1.21.4")
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.cloud:spring-cloud-dependencies:2025.0.3")
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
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
