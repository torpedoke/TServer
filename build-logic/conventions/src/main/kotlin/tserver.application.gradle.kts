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

distributions {
    main {
        contents {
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
tasks.register<Sync>("devDistribution") {
    group = "distribution"
    description = "Build a runnable development directory at dist/dev/tserver."
    with(distributions.named("main").get().contents)
    into(rootProject.layout.projectDirectory.dir("dist/dev/tserver"))
    preserve { include("maps/**", "mods/**", "plugins/**") }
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
