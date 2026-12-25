plugins {
    kotlin("jvm") version "2.4.21"
}

repositories { mavenCentral() }
dependencyLocking { lockAllConfigurations() }

// This is an independent SDK consumer: no project(), includeBuild or host implementation dependency.
val sdkJar = providers.gradleProperty("sdkJar").map { file(it) }
    .orElse(layout.projectDirectory.file("libs/tserver-plugin-api-0.1.0.jar").asFile)
require(sdkJar.get().isFile) { "Provide -PsdkJar=<absolute path to the matching API29 SDK jar>" }

dependencies {
    compileOnly(files(sdkJar))
    testImplementation(files(sdkJar))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
}

kotlin { jvmToolchain(21) }
tasks.test { useJUnitPlatform() }
version = "0.1.0"
