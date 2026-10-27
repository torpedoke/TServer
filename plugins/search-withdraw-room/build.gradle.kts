plugins {
    id("tserver.kotlin-library")
}

dependencies {
    compileOnly(project(":server-api"))
    testImplementation(project(":server-api"))
}

sourceSets.main {
    kotlin.srcDir("../search-withdraw-common/src/main/kotlin")
}

tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
