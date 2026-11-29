import org.gradle.api.tasks.bundling.Jar

plugins {
    id("tserver.kotlin-library") apply false
    id("tserver.application") apply false
}

version = "0.1.0"

// 把插件开发所需的公共契约发布到本机 Maven 仓库，供 TS-Plugins 下的独立插件项目使用。
tasks.register("publishApi") {
    group = "publishing"
    description = "Publish room-contract and server-api to the local Maven repository for plugin projects."
    dependsOn(":room-contract:publishToMavenLocal", ":server-api:publishToMavenLocal")
}

// 把公共契约合并成一个外部插件作者可直接使用的 jar（等同 HPS 的 Core.jar）。
// 只含 tserver.api / tserver.room 契约，不含宿主实现，不能打进插件 JAR。
val pluginApiDir = layout.projectDirectory.dir("dist/plugin-api")
val contractProjects = listOf(":room-contract", ":server-api")

fun Project.contractArchive(taskName: String) =
    tasks.named<Jar>(taskName).flatMap { it.archiveFile }

val pluginSdkJar = tasks.register<Jar>("pluginSdkJar") {
    group = "distribution"
    description = "Merge the room and server contracts into the plugin SDK jar."
    archiveBaseName = "tserver-plugin-api"
    archiveVersion = provider { project.version.toString() }
    destinationDirectory = pluginApiDir
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(rootProject.file("LICENSE")) { into("META-INF") }
    contractProjects.forEach { path ->
        val archive = project(path).contractArchive("jar")
        dependsOn(archive)
        from({ zipTree(archive) })
    }
    exclude("META-INF/MANIFEST.MF")
}

val pluginSdkSourcesJar = tasks.register<Jar>("pluginSdkSourcesJar") {
    group = "distribution"
    description = "Merge the room and server contract sources into the plugin SDK sources jar."
    archiveBaseName = "tserver-plugin-api"
    archiveClassifier = "sources"
    archiveVersion = provider { project.version.toString() }
    destinationDirectory = pluginApiDir
    duplicatesStrategy = DuplicatesStrategy.FAIL
    from(rootProject.file("LICENSE")) { into("META-INF") }
    contractProjects.forEach { path ->
        val archive = project(path).contractArchive("sourcesJar")
        dependsOn(archive)
        from({ zipTree(archive) })
    }
    exclude("META-INF/MANIFEST.MF")
}

tasks.register("pluginSdk") {
    group = "distribution"
    description = "Build the plugin SDK and its sources jar."
    dependsOn(pluginSdkJar, pluginSdkSourcesJar)
}

val pythonExecutable = providers.environmentVariable("PYTHON").orElse("python")
tasks.register<Exec>("testReleaseScripts") {
    group = "verification"
    description = "Run the self-contained Python release, control CLI, and probe-verdict tests."
    workingDir(rootProject.file("scripts"))
    commandLine(
        pythonExecutable.get(),
        "-X",
        "utf8",
        "-m",
        "unittest",
        "-v",
        "test_release_distribution",
        "test_cluster_control",
        "test_basic_room_features_probe",
    )
}
