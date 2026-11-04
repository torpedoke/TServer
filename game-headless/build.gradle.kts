plugins {
    id("tserver.kotlin-library")
}

dependencies {
    api(project(":game-contract"))
    implementation(libs.asm)
    implementation(libs.asm.tree)
    // 验证官方适配器与会话后置校验的组合；生产依赖仍只指向 game-contract。
    testImplementation(project(":server-runtime"))
}

// @TempDir 默认落在用户 %TEMP%（Windows 上常被安全软件占用），清理时会 AccessDenied。
// 把测试 JVM 的临时目录固定在项目 build 下，既避免噪声也不影响生产运行。
tasks.withType<Test>().configureEach {
    // Fixture selection is a test input: changing it must not reuse earlier skipped results.
    listOf("TSERVER_GAME_DIR", "TSERVER_TEST_ENGINE_DIR", "TSERVER_INSPECT_GAME_DIR").forEach { name ->
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
