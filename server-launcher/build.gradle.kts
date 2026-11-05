plugins {
    id("tserver.application")
}

dependencies {
    implementation(project(":server-runtime"))
    implementation(project(":server-storage-jdbc"))
    implementation(project(":game-headless"))
    implementation(project(":server-web"))
    implementation(libs.gson)
    testImplementation(project(":plugin-fixed-teams"))
}

// 测试 JVM 的临时目录固定在项目 build 下，避免 %TEMP% 被占用时 JUnit 清理报 AccessDenied。
tasks.withType<Test>().configureEach {
    // Fixture selection is a test input: changing it must not reuse earlier skipped results.
    listOf("TSERVER_GAME_DIR", "TSERVER_TEST_ENGINE_DIR", "TSERVER_INSPECT_GAME_DIR",
        "TSERVER_TEST_MODS_DIR", "TSERVER_TEST_MOD_ID").forEach { name ->
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
