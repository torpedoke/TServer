import com.github.gradle.node.npm.task.NpmTask
import com.github.gradle.node.npm.task.NpmSetupTask

plugins {
    id("tserver.kotlin-library")
    id("com.github.node-gradle.node") version "7.1.0"
}

dependencies {
    compileOnly(project(":server-api"))
    testImplementation(project(":server-api"))
}

// Node is a development tool only. The plugin JAR carries plain browser assets.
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
    description = "Compile and bundle the TypeScript administration panel."
    dependsOn(installPanelDependencies)
    inputs.files(fileTree(frontendDirectory) { include("**/*.ts", "**/*.html", "**/*.css") })
    inputs.files("package.json", "package-lock.json", "tsconfig.json", "playwright.config.ts")
    inputs.file("tools/copy-assets.js")
    inputs.files(fileTree("tests") { include("**/*.ts") })
    outputs.dir(frontendOutput)
    args.set(listOf("run", "build"))
}

tasks.processResources {
    dependsOn(compilePanel)
    into("panel") {
        from(frontendOutput) { include("index.html", "panel.css", "app.js") }
    }
}
