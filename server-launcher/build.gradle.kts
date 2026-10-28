plugins {
    id("tserver.application")
}

dependencies {
    implementation(project(":server-runtime"))
    implementation(project(":server-storage-jdbc"))
    implementation(project(":game-headless"))
    implementation(project(":server-web"))
    implementation(libs.gson)
    testImplementation(project(":plugin-search-withdraw-core"))
}

// 测试 JVM 的临时目录固定在项目 build 下，避免 %TEMP% 被占用时 JUnit 清理报 AccessDenied。
tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
