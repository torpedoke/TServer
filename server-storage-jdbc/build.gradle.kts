plugins { id("tserver.kotlin-library") }
dependencies {
    implementation(project(":server-runtime"))
    implementation(project(":server-api"))
    implementation(libs.sqlite.jdbc)
}
tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
