@file:OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)

plugins {
    id("tserver.kotlin-library")
    `maven-publish`
}

kotlin {
    abiValidation {
        referenceDumpDir = layout.projectDirectory.dir("api")
    }
}

dependencies {
    api(project(":room-contract"))
}

// 外部插件项目通过本地 Maven 仓库依赖本模块：
//   ./gradlew :server-api:publishToMavenLocal :room-contract:publishToMavenLocal
// 版本与发行包一致；插件侧只需要一段 compileOnly 坐标。
group = "tserver"
version = rootProject.version

java {
    withSourcesJar()
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
        }
    }
}
