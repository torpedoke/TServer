plugins {
    id("tserver.kotlin-library")
}

dependencies {
    api(project(":game-contract"))
    implementation(libs.asm)
    implementation(libs.asm.tree)
}

// @TempDir 默认落在用户 %TEMP%（Windows 上常被安全软件占用），清理时会 AccessDenied。
// 把测试 JVM 的临时目录固定在项目 build 下，既避免噪声也不影响生产运行。
tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
