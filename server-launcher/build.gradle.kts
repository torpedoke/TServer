import java.security.MessageDigest
import java.util.Properties
import java.util.jar.JarFile

plugins {
    id("tserver.application")
}

val bundledEntryFlow by configurations.creating { isTransitive = false }

dependencies {
    bundledEntryFlow(project(":plugin-entry-flow"))
    implementation(project(":server-runtime"))
    implementation(project(":server-storage-jdbc"))
    implementation(project(":game-headless"))
    implementation(project(":server-web"))
    implementation(libs.gson)
    testImplementation(project(":plugin-fixed-teams"))
}

// 测试 JVM 的临时目录固定在项目 build 下，避免 %TEMP% 被占用时 JUnit 清理报 AccessDenied。
tasks.withType<Test>().configureEach {
    // Fixture selection is a test input: changing it must not reuse earlier skipped results.
    listOf("TSERVER_GAME_DIR", "TSERVER_TEST_ENGINE_DIR", "TSERVER_INSPECT_GAME_DIR",
        "TSERVER_TEST_MODS_DIR", "TSERVER_TEST_MOD_ID").forEach { name ->
        inputs.property(name, providers.environmentVariable(name).orElse(""))
    }
    val testTmp = layout.buildDirectory.dir("test-tmp")
    systemProperty("java.io.tmpdir", testTmp.get().asFile.absolutePath)
    doFirst { testTmp.get().asFile.mkdirs() }
}

// Explicit external credential-provider consumer fixture; not part of ordinary host regression.
tasks.named<Test>("test") {
    inputs.files(bundledEntryFlow)
    doFirst { systemProperty("bundledEntryFlowJar", bundledEntryFlow.singleFile.absolutePath) }
    useJUnitPlatform { excludeTags("external-entry-provider") }
}

// An operator can add Maker's provider to a standalone node without making it a host dependency.
tasks.register<Zip>("rwjsAddonZip") {
    group = "distribution"
    description = "Package the selected RWJS provider and expansion launch tools for a standalone TServer home."
    archiveFileName.set("tserver-rwjs-addon.zip")
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
    val providerJar = providers.gradleProperty("rwjsIdentityJar").map { rootProject.file(it) }
    from(providerJar.map { listOf(it) }.orElse(emptyList())) {
        into("plugins")
        rename { "rwjs-uas-identity.jar" }
    }
    from(rootProject.file("tools/expansion-tools")) {
        include("game_expansion.py", "serve_expansion.py", "start-with-expansion.sh", "start-with-expansion.ps1", "README.md", "开发指南.md")
        into("tools/expansion-tools")
    }
    from(rootProject.file("docs/RWJS区服接入.md"))
    doFirst {
        val jar = providerJar.orNull ?: error("Supply the Maker provider with -PrwjsIdentityJar=<jar>")
        require(jar.isFile) { "RWJS provider JAR missing: $jar" }
        JarFile(jar).use { archive ->
            val entry = requireNotNull(archive.getJarEntry("tserver-plugin.properties")) { "Missing plugin descriptor" }
            val descriptor = Properties()
            archive.getInputStream(entry).use(descriptor::load)
            require(descriptor.getProperty("id") == "rwjs-uas-identity") { "Expected rwjs-uas-identity" }
        }
    }
}
val externalEntryProviderTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Load an explicitly fingerprinted name-password-entry consumer through the real isolated host."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("external-entry-provider") }
    filter { includeTestsMatching("tserver.launcher.entry.ExternalEntryProviderIntegrationTest"); isFailOnNoMatchingTests = true }
    val providerJar = providers.gradleProperty("entryProviderJar").orElse(providers.environmentVariable("ENTRY_PROVIDER_JAR"))
    val providerSha = providers.gradleProperty("entryProviderSha256").orElse(providers.environmentVariable("ENTRY_PROVIDER_SHA256"))
    inputs.property("entryProviderJar", providerJar.orElse(""))
    inputs.property("entryProviderSha256", providerSha.orElse(""))
    outputs.upToDateWhen { false }
    outputs.cacheIf { false }
    doFirst {
        val location = providerJar.orNull ?: error("Provide -PentryProviderJar and -PentryProviderSha256 explicitly")
        val expected = providerSha.orNull ?: error("Provide the confirmed entryProviderSha256 explicitly")
        require(expected.matches(Regex("[0-9a-fA-F]{64}"))) { "Invalid entryProviderSha256" }
        val artifact = file(location)
        require(artifact.isFile) { "Entry provider artifact is absent" }
        val actual = MessageDigest.getInstance("SHA-256").digest(artifact.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(actual.equals(expected, ignoreCase = true)) { "Entry provider SHA-256 mismatch" }
        systemProperty("entryProviderJar", artifact.absolutePath)
        systemProperty("entryProviderSha256", expected.lowercase())
    }
}
