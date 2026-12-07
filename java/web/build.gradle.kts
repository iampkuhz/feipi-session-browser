plugins {
    id("feipi.java-library")
}

dependencies {
    implementation(project(":java:validation"))
    implementation(project(":java:common"))
    implementation(project(":java:application"))
    implementation(project(":java:core-domain"))
    implementation(libs.slf4j.api)
    implementation(libs.bundles.web)
    implementation("org.commonmark:commonmark-ext-gfm-tables:${libs.versions.commonmark.get()}")
    implementation(libs.bundles.jackson)
    implementation(libs.aircompressor)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testImplementation(libs.jackson.databind)
    testImplementation(libs.javalin.testtools)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(project(":java:tests:support"))
    testImplementation(project(path = ":java:index-store-sqlite"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// 资源反馈不启动整个 Web HTTP/导出测试模块；根 check 仍运行原 test。
tasks.register<Test>("webResourceContractTest") {
    description = "运行模板和静态资源的专用契约测试"
    group = "verification"
    val source = sourceSets["test"]
    testClassesDirs = source.output.classesDirs
    classpath = source.runtimeClasspath
    filter {
        includeTestsMatching("*DashboardTemplateContractTest")
        includeTestsMatching("*ListShellTemplateContractTest")
        includeTestsMatching("*WebStaticResourceContractTest")
        if (!providers.gradleProperty("feipiWebStaticOnly").isPresent) {
            includeTestsMatching("*SessionDetailPageTest")
        }
    }
}
