plugins {
    id("tserver.kotlin-library")
}

dependencies {
    api(project(":game-contract"))
    api(project(":server-api"))
    testImplementation(project(":plugin-room-messages"))
    testImplementation(project(":plugin-unit-commands"))
    testImplementation(project(":plugin-auto-start"))
    testImplementation(project(":plugin-search-withdraw-room"))
}

// 测试 JVM 的临时目录固定在项目 build 下，避免 %TEMP% 被占用时 JUnit 清理报 AccessDenied。
tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
