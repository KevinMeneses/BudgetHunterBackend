import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("org.springframework.boot") version "4.2.1"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    kotlin("plugin.jpa") version "2.4.21"
    id("org.jlleitschuh.gradle.ktlint") version "14.2.0"
    id("io.gitlab.arturbosch.detekt") version "1.23.8"
    id("org.jetbrains.kotlinx.kover") version "0.9.11"
}

group = "com.budgethunter"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_17
}

repositories {
    mavenCentral()
}

dependencies {
    // Security: Force commons-lang3 to secure version (fixes CVE - Uncontrolled Recursion vulnerability)
    implementation("org.apache.commons:commons-lang3:3.22.0")

    // Spring Boot Starters
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-webflux") // For Flux SSE support
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-actuator") // Health checks & monitoring
    // RestClient.Builder for Gemini and RevenueCat: its auto-configuration lives in a module of its own since Boot 4
    implementation("org.springframework.boot:spring-boot-starter-restclient")

    // Kotlin
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor") // Coroutines ↔ Reactor bridge

    // OpenAPI/Swagger Documentation
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.3.1")

    // Rate Limiting (Token Bucket algorithm)
    implementation("com.bucket4j:bucket4j-core:8.10.1")

    // Google ID token verification (Sign in with Google)
    implementation("com.google.api-client:google-api-client:2.9.1")

    constraints {
        // Guava only arrives through google-api-client and friends, which settle on
        // 33.4.8-android: affected by CVE-2026-102554 (deserialization OOM, fixed in 33.7.2) and
        // CVE-2026-118042 (quadratic HashBiMap/LinkedHashMultimap, fixed in 33.8.0). The -jre
        // flavour is the one meant for a server JVM.
        implementation("com.google.guava:guava:33.8.0-jre") {
            because("CVE-2026-102554, CVE-2026-118042")
        }
    }

    // JWT
    implementation("io.jsonwebtoken:jjwt-api:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.13.0")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.13.0")

    // Database
    runtimeOnly("com.h2database:h2")
    runtimeOnly("org.postgresql:postgresql")

    // Schema migrations, applied by the app itself on startup under the production profile.
    // flyway-database-postgresql is not optional: since Flyway 10 the Postgres support lives
    // outside flyway-core, and Flyway refuses to run against Postgres without it.
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")

    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-starter-restclient-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient") // TestRestTemplate
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("io.mockk:mockk:1.14.13")
    testImplementation("org.springframework.boot:spring-boot-starter-webflux") // For WebTestClient
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test") // For runTest
    testImplementation("io.projectreactor:reactor-test") // For StepVerifier
}

// compilerOptions, not kotlinOptions: the latter is gone from Kotlin 2.1's Gradle plugin, which
// is why bumping any one Kotlin plugin on its own stopped the build script from compiling. This
// DSL has existed since 1.8, so it works on the current version too.
tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// Quality gates run by CI (.github/workflows/ci.yml). ktlint runs with no baseline: with the
// style pinned in .editorconfig the tree already passes, so any new violation fails the build
// immediately. detekt still starts from one - its findings are design issues that need reading,
// not reformatting. Regenerate it with `./gradlew detektBaseline` only when accepting debt.
ktlint {
    version.set("1.3.1")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(file("config/detekt/detekt.yml"))
    baseline = file("config/detekt/baseline.xml")
}

// detekt refuses to run on any Kotlin but the one it was compiled against, while the Spring
// dependency-management plugin bumps every configuration to the project's Kotlin version - hence
// the pin. It has to move with detekt: 1.23.7 wanted 2.0.10, 1.23.8 wants 2.0.21. When a detekt
// bump fails with "compiled with Kotlin X but is currently running with Y", this is the line.
configurations.matching { it.name == "detekt" }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") useVersion("2.0.21")
    }
}

// ktlint has the same problem: its engine embeds the Kotlin compiler it was built with (1.3.1:
// 1.9.24), and run against the 2.4 the dependency-management plugin forces on it, it fails to
// start with "Extensions storage is not registered". That, not the engine's age, is what broke
// ktlint on the Kotlin 2.4 bump; pinning keeps the engine and its rules as they were. Move this
// with `ktlint { version }` above.
configurations.matching { it.name.startsWith("ktlint") }.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlin") useVersion("1.9.24")
    }
}

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = "17"
    reports {
        html.required.set(true)
        sarif.required.set(true)
        xml.required.set(false)
        txt.required.set(false)
    }
}

// Coverage floor enforced by `./gradlew check` (line coverage was ~86% when this was added).
kover {
    reports {
        verify {
            rule {
                minBound(80)
            }
        }
    }
}
