plugins {
    id("llmgw.kotlin-jvm")
    `java-test-fixtures`
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(project(":gateway-core"))
    implementation(libs.spring.r2dbc)
    implementation(libs.r2dbc.postgresql)
    implementation(libs.caffeine)
    implementation(libs.lettuce.core)
    implementation(libs.kotlinx.coroutines.reactor)
    implementation(libs.slf4j.api)
    // `implementation`, so no other module can compile against the SDK (ADR-OBS-01-001).
    implementation(libs.opentelemetry.sdk)
    implementation(libs.opentelemetry.exporter.otlp)
    implementation(libs.opentelemetry.exporter.common)
    testImplementation(testFixtures(project(":gateway-core")))
    testImplementation(testFixtures(project))
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(libs.logback.classic)
    testImplementation(libs.blockhound.junit.platform)
    testImplementation(libs.kotlinx.coroutines.test)
    testFixturesImplementation(platform(libs.spring.boot.dependencies))
    testFixturesApi(project(":gateway-core"))
    testFixturesImplementation(libs.blockhound)
    testFixturesApi(libs.opentelemetry.sdk.testing)
    "integrationTestImplementation"(project(":test-support"))
    "integrationTestImplementation"(libs.r2dbc.pool)
    "integrationTestImplementation"(libs.flyway.core)
    "integrationTestImplementation"(libs.awaitility)
    "integrationTestRuntimeOnly"(libs.flyway.database.postgresql)
}

// BlockHound on JDK 25 (FND-01 U8); llmgw.spring-app does the same for app modules.
tasks.withType<Test>().configureEach {
    jvmArgs("-XX:+AllowRedefinitionToAddDeleteMethods")
}

kover {
    currentProject {
        sources {
            excludedSourceSets.add("testFixtures")
        }
    }
}

tasks.named("check") {
    dependsOn("detektTestFixtures")
}
