import com.github.gradle.node.npm.task.NpmSetupTask
import com.github.gradle.node.npm.task.NpmTask

plugins {
    id("tserver.kotlin-library")
    id("com.github.node-gradle.node") version "7.1.0"
}

dependencies {
    compileOnly(project(":server-api"))
    testImplementation(project(":server-api"))
}

sourceSets.main {
    kotlin.srcDir("../search-withdraw-common/src/main/kotlin")
}

// Node 只是构建工具：插件 JAR 里只有编译后的静态资源，运行时不需要 Node。
val frontendDirectory = layout.projectDirectory.dir("web")
val frontendOutput = layout.buildDirectory.dir("web/panel")

node {
    download.set(true)
    version.set("24.13.0")
}

tasks.named<NpmSetupTask>("npmSetup") {
    args.set(listOf("ci", "--no-audit", "--no-fund"))
}

tasks.named("npmInstall") { enabled = false }

val installPanelDependencies by tasks.registering(NpmTask::class) {
    description = "Install the locked frontend dependencies for a clean build."
    dependsOn(tasks.named("npmSetup"))
    inputs.files("package.json", "package-lock.json")
    outputs.dir(layout.projectDirectory.dir("node_modules"))
    args.set(listOf("ci", "--no-audit", "--no-fund"))
}

val compilePanel by tasks.registering(NpmTask::class) {
    description = "Type-check and bundle the search-withdraw account panel."
    dependsOn(installPanelDependencies)
    inputs.files(fileTree(frontendDirectory) { include("**/*.ts", "**/*.html", "**/*.css") })
    inputs.files("package.json", "package-lock.json", "tsconfig.json")
    inputs.file("tools/copy-assets.js")
    outputs.dir(frontendOutput)
    args.set(listOf("run", "build"))
}

tasks.processResources {
    dependsOn(compilePanel)
    into("panel") {
        from(frontendOutput) { include("index.html", "panel.css", "app.js") }
    }
}

tasks.withType<Test>().configureEach {
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}
