plugins {
    id("tserver.kotlin-library") apply false
    id("tserver.application") apply false
}

// 搜打撤是单独构建的示例插件，不进入官方服务端发行包或默认加载集合。
val optionalSearchWithdrawPlugins = configurations.create("optionalSearchWithdrawPlugins") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    add(optionalSearchWithdrawPlugins.name, project(":plugin-search-withdraw-core"))
    add(optionalSearchWithdrawPlugins.name, project(":plugin-search-withdraw-room"))
    add(optionalSearchWithdrawPlugins.name, project(":plugin-search-withdraw-web"))
}

val optionalSearchWithdrawFileNames = mapOf(
    "plugin-search-withdraw-core" to "tserver-search-withdraw-core.jar",
    "plugin-search-withdraw-room" to "tserver-search-withdraw-room.jar",
    "plugin-search-withdraw-web" to "tserver-search-withdraw-web.jar",
)

tasks.register<Zip>("searchWithdrawPluginBundle") {
    group = "distribution"
    description = "Build the optional Search Withdraw plugin package without bundling it with TServer."
    archiveFileName.set("tserver-search-withdraw-plugins.zip")
    destinationDirectory.set(layout.buildDirectory.dir("optional-plugins"))
    from("plugins/search-withdraw-room/README.txt") {
        into("")
        rename { "README.txt" }
    }
    from(optionalSearchWithdrawPlugins) {
        into("plugins")
        rename { originalName ->
            val projectName = optionalSearchWithdrawFileNames.keys.firstOrNull { key ->
                originalName == "$key.jar" || (originalName.startsWith("$key-") && originalName.endsWith(".jar"))
            }
            projectName?.let(optionalSearchWithdrawFileNames::getValue)
                ?: throw GradleException("可选搜打撤插件没有配置发行文件名：$originalName")
        }
    }
}
