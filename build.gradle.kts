plugins {
    id("tserver.kotlin-library") apply false
    id("tserver.application") apply false
}

// 把插件开发所需的公共契约发布到本机 Maven 仓库，供 TS-Plugins 下的独立插件项目使用。
tasks.register("publishApi") {
    group = "publishing"
    description = "Publish room-contract and server-api to the local Maven repository for plugin projects."
    dependsOn(":room-contract:publishToMavenLocal", ":server-api:publishToMavenLocal")
}

// 把公共契约合并成一个外部插件作者可直接使用的 jar（等同 HPS 的 Core.jar）。
// 只含 tserver.api / tserver.room 契约，不含宿主实现，不能打进插件 JAR。
val pluginApiDir = layout.projectDirectory.dir("dist/plugin-api")
tasks.register("pluginSdk") {
    group = "distribution"
    description = "Merge room-contract and server-api into a single plugin SDK jar for external authors."
    dependsOn(":room-contract:jar", ":room-contract:sourcesJar", ":server-api:jar", ":server-api:sourcesJar")
    // 用 Provider<File> 而不是提前取 File，避免把任务路径写死在脚本里。
    val contractJars = listOf(":room-contract", ":server-api").map { path ->
        project(path).provider { project(path).tasks.named<Jar>("jar").get().archiveFile.get().asFile }
    }
    val contractSources = listOf(":room-contract", ":server-api").map { path ->
        project(path).provider { project(path).tasks.named<Jar>("sourcesJar").get().archiveFile.get().asFile }
    }
    val outputDir = pluginApiDir.asFile
    inputs.files(contractJars, contractSources)
    outputs.dir(outputDir)
    doLast {
        fun merge(target: java.io.File, parts: List<java.io.File>) {
            val seen = HashSet<String>()
            java.util.zip.ZipOutputStream(target.outputStream().buffered()).use { out ->
                for (part in parts) {
                    java.util.zip.ZipFile(part).use { source ->
                        for (entry in source.entries()) {
                            // 保留 META-INF/*.kotlin_module：Kotlin 元数据丢了，Kotlin 插件侧就看不到扩展函数。
                            if (entry.isDirectory || entry.name.endsWith("MANIFEST.MF")) continue
                            require(seen.add(entry.name)) { "公共契约 jar 存在重名条目：${entry.name}" }
                            out.putNextEntry(java.util.zip.ZipEntry(entry.name))
                            source.getInputStream(entry).use { it.copyTo(out) }
                            out.closeEntry()
                        }
                    }
                }
            }
        }
        outputDir.mkdirs()
        merge(outputDir.resolve("tserver-plugin-api-0.1.0.jar"), contractJars.map { it.get() })
        merge(outputDir.resolve("tserver-plugin-api-0.1.0-sources.jar"), contractSources.map { it.get() })
        logger.lifecycle("插件 SDK 已生成：${outputDir.resolve("tserver-plugin-api-0.1.0.jar")}")
    }
}
