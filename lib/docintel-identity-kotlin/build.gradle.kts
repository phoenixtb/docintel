import org.springframework.boot.gradle.plugin.SpringBootPlugin

// The identity code every Kotlin service shares: the tenant id rule, the verifier of the
// gateway's identity token, and the signer and verifier of service tokens
// (docs/contracts/internal-auth.md, docs/contracts/tenant-id.md). No Spring: a service wires
// these classes into its own filter chain. Consumed as a Gradle included build.
plugins {
    kotlin("jvm") version "1.9.25"
    `java-library`
    // Not applied: only its dependency versions are used, so that this module compiles against
    // what the services run with.
    id("org.springframework.boot") version "3.5.16" apply false
    id("io.spring.dependency-management") version "1.1.7"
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

dependencyManagement {
    imports {
        mavenBom(SpringBootPlugin.BOM_COORDINATES)
    }
}

// As in the services: the current patch release of the line Boot 3.5.16 manages (docs/versions.md).
extra["jackson-bom.version"] = "2.21.10"

dependencies {
    // ES256 signing and verification; the version line the gateway gets through
    // spring-security-oauth2-jose. Part of this module's API: keys and claims appear in it.
    api("com.nimbusds:nimbus-jose-jwt:9.37.4")

    // IdentityHeaderRequest wraps a servlet request; the service brings the container.
    compileOnly("jakarta.servlet:jakarta.servlet-api")

    testImplementation("jakarta.servlet:jakarta.servlet-api")
    testImplementation("org.springframework:spring-test")
    testImplementation("org.springframework:spring-web")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}
