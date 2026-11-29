import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

plugins {
    id("tserver.kotlin-library")
    application
}

application {
    applicationName = "tserver"
    mainClass.set("tserver.launcher.MainKt")
}

// 打包时显式给出的官方 1.15 运行目录（内含 game-lib.jar、assets/、libs/）。
// 没有该属性时 build 和 test 照常；packageDistribution 会失败并说明原因。
val engineDirProperty = providers.gradleProperty("engineDir")
// 本工作区默认查找仓库旁的 _engine_src；其他环境用 -PengineDir 或 TSERVER_GAME_DIR 覆盖。
val workspaceEngineDir = rootProject.layout.projectDirectory.dir("../_engine_src/official115").asFile.absolutePath
val engineDir = engineDirProperty
    .orElse(providers.environmentVariable("TSERVER_GAME_DIR"))
    .orElse(workspaceEngineDir)
    .map { layout.projectDirectory.dir(it) }

val builtinPlugins = configurations.create("builtinPlugins") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies {
    add(builtinPlugins.name, project(":plugin-room-commands"))
    add(builtinPlugins.name, project(":plugin-room-messages"))
    add(builtinPlugins.name, project(":plugin-unit-commands"))
    add(builtinPlugins.name, project(":plugin-admin-panel"))
    add(builtinPlugins.name, project(":plugin-auto-start"))
    add(builtinPlugins.name, project(":plugin-fixed-teams"))
    add(builtinPlugins.name, project(":plugin-entry-flow"))
    add(builtinPlugins.name, project(":plugin-rwjs-identity"))
    add(builtinPlugins.name, project(":plugin-rwjs-listing"))
}

// 每个内置插件按项目名映射到发行包内的固定文件名。
// 不能对所有 jar 统一 rename 成一个名字，否则多插件时后一个会覆盖前一个。
val builtinPluginFileNames = mapOf(
    "plugin-room-commands" to "tserver-room-commands.jar",
    "plugin-room-messages" to "tserver-room-messages.jar",
    "plugin-unit-commands" to "tserver-unit-commands.jar",
    "plugin-admin-panel" to "tserver-admin.jar",
    "plugin-auto-start" to "tserver-auto-start.jar",
    "plugin-fixed-teams" to "tserver-fixed-teams.jar",
    "plugin-entry-flow" to "tserver-entry-flow.jar",
    "plugin-rwjs-identity" to "tserver-rwjs-identity.jar",
    "plugin-rwjs-listing" to "tserver-rwjs-listing.jar",
)

distributions {
    main {
        contents {
            from(rootProject.file("LICENSE"))
            from(builtinPlugins) {
                into("plugins")
                rename { originalName ->
                    val projectName = builtinPluginFileNames.keys.firstOrNull { key ->
                        originalName == "$key.jar" || (originalName.startsWith("$key-") && originalName.endsWith(".jar"))
                    }
                    projectName?.let(builtinPluginFileNames::getValue)
                        ?: throw GradleException("内置插件 jar 没有配置发行文件名：$originalName")
                }
            }
            // 官方运行资源以普通文件放进 engine/official115/，libs/ 原样保留。
            // 拷贝是文件拷贝；源码仓库不保存这些二进制，构建脚本里也不写本机路径。
            if (engineDir.isPresent) {
                from(engineDir) {
                    into("engine/official115")
                    include("game-lib.jar", "assets/**", "libs/**")
                }
            }
        }
    }
}

tasks.named<Zip>("distZip") {
    archiveBaseName.set("tserver")
    // 发行压缩包解压后的根目录固定为 tserver/：根目录名取自归档名，去掉版本号。
    archiveVersion.set("")
}

tasks.named<Tar>("distTar") {
    archiveVersion.set("")
}

tasks.register("runServer") {
    group = "application"
    description = "Start TServer."
    dependsOn(tasks.named("run"))
}

tasks.register("packageDistribution") {
    group = "distribution"
    description = "Package the server distribution."
    dependsOn(tasks.named("distZip"))
}

tasks.register("dev") {
    group = "distribution"
    description = "Build the runnable development directory using the configured engine directory."
    dependsOn(tasks.named("devDistribution"))
}

// 和发行包使用同一份布局，直接生成可运行目录，不压缩。
val devDistributionTask = tasks.register<Sync>("devDistribution") {
    group = "distribution"
    description = "Build a runnable development directory at dist/dev/tserver."
    with(distributions.named("main").get().contents)
    into(rootProject.layout.projectDirectory.dir("dist/dev/tserver"))
    preserve { include("maps/**", "mods/**", "plugins/**", "config/**") }
}

// 优先使用 PowerShell 7；旧环境可用 TSERVER_POWERSHELL 指定 powershell.exe。
val powerShellExecutable = providers.environmentVariable("TSERVER_POWERSHELL").orElse("pwsh.exe")

// Git Bash 下 Gradle 的 native.encoding 可能仍是 GBK；按 UTF-8 解码子进程输出后再交给 Gradle 日志。
fun Exec.captureUtf8Output() {
    val output = ByteArrayOutputStream()
    standardOutput = output
    errorOutput = output
    isIgnoreExitValue = true
    doLast {
        val text = String(output.toByteArray(), StandardCharsets.UTF_8).trimEnd()
        if (text.isNotEmpty()) {
            text.lineSequence().forEach(logger::lifecycle)
        }
        executionResult.get().assertNormalExitValue()
    }
}

// 停掉旧的 TServer 后再生成并启动 dist/dev/tserver。
// 内置 run 仍然保留为 Application 插件提供的源码运行任务。
val stopDevTask = tasks.register<Exec>("stopDev") {
    group = "application"
    description = "Stop a running TServer development instance."
    commandLine(
        powerShellExecutable.get(),
        "-NoProfile",
        "-ExecutionPolicy",
        "Bypass",
        "-File",
        rootProject.file("scripts/tserver-dev.ps1").absolutePath,
        "-StopOnly",
    )
    captureUtf8Output()
}

devDistributionTask.configure { mustRunAfter(stopDevTask) }

val startDevTask = tasks.register<Exec>("startDev") {
    group = "application"
    description = "Start the built dist/dev/tserver in a visible window."
    commandLine(
        powerShellExecutable.get(),
        "-NoProfile",
        "-ExecutionPolicy",
        "Bypass",
        "-File",
        rootProject.file("scripts/tserver-dev.ps1").absolutePath,
        "-StartOnly",
    )
    captureUtf8Output()
}

startDevTask.configure { mustRunAfter(devDistributionTask) }

tasks.register("runDev") {
    group = "application"
    description = "Stop the old server, build dist/dev/tserver, and start it in a visible window."
    dependsOn(stopDevTask, devDistributionTask, startDevTask)
}

tasks.named<Sync>("installDist") {
    preserve { include("maps/**", "mods/**", "plugins/**") }
}
// 打发行包必须有官方运行目录，否则直接失败，不打出一个缺引擎的发行包假装成功。
gradle.taskGraph.whenReady {
    val requested = allTasks.firstOrNull {
        it.project == project && it.name in setOf("packageDistribution", "devDistribution")
    }
    if (requested == null) {
        return@whenReady
    }
    val dir = engineDir.orNull
    if (dir == null) {
        throw GradleException(
            "${requested.name} 缺少 -PengineDir=<准备好的 official115 目录>（内含 game-lib.jar、assets/、libs/）。" +
                "没有官方运行目录时不打发行包；build 和 test 不需要该属性。",
        )
    }
    val dirFile = dir.asFile
    require(dirFile.isDirectory) { "-PengineDir 指向的不是目录: $dirFile" }
    require(dirFile.resolve("game-lib.jar").isFile) { "-PengineDir 缺少 game-lib.jar 文件: $dirFile" }
    for (entry in listOf("assets", "libs")) {
        require(dirFile.resolve(entry).isDirectory) { "-PengineDir 缺少 $entry 目录: $dirFile" }
    }
}
