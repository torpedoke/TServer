import java.security.MessageDigest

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

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("external-plugin") }
}

tasks.register<Test>("externalPluginCompatibilityTest") {
    group = "verification"
    description = "Verify the explicitly supplied dark-forest plugin's real SQL schema against JDBC storage."
    val testSourceSet = sourceSets.named("test")
    testClassesDirs = testSourceSet.get().output.classesDirs
    classpath = testSourceSet.get().runtimeClasspath
    dependsOn(tasks.named("testClasses"))
    useJUnitPlatform { includeTags("external-plugin") }
    filter { includeTestsMatching("tserver.storage.jdbc.ExternalConsumerCompatibilityTest") }

    val pluginJar = providers.gradleProperty("externalPluginJar")
        .orElse(providers.environmentVariable("EXTERNAL_PLUGIN_JAR"))
    val pluginSha256 = providers.gradleProperty("externalPluginSha256")
        .orElse(providers.environmentVariable("EXTERNAL_PLUGIN_SHA256"))
    inputs.property("externalPluginJar", pluginJar.orElse(""))
    inputs.property("externalPluginSha256", pluginSha256.orElse(""))
    // Every explicit invocation must validate the supplied artifact, even after a prior success.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("External artifact validation must execute on every invocation") { true }
    doFirst {
        val configuredJar = pluginJar.orNull
        val configuredSha256 = pluginSha256.orNull
        require(!configuredJar.isNullOrBlank()) {
            "externalPluginCompatibilityTest requires -PexternalPluginJar or EXTERNAL_PLUGIN_JAR"
        }
        require(!configuredSha256.isNullOrBlank()) {
            "externalPluginCompatibilityTest requires -PexternalPluginSha256 or EXTERNAL_PLUGIN_SHA256"
        }
        require(configuredSha256.matches(Regex("[0-9a-fA-F]{64}"))) {
            "externalPluginSha256 must contain exactly 64 hexadecimal characters"
        }
        val jar = project.file(configuredJar)
        require(jar.isFile) { "External plugin JAR is not a regular file: $jar" }
        val digest = MessageDigest.getInstance("SHA-256")
        jar.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
        require(actualSha256.equals(configuredSha256, ignoreCase = true)) {
            "External plugin JAR SHA-256 mismatch: $jar; expected=$configuredSha256, actual=$actualSha256"
        }
        logger.lifecycle("External plugin schema fixture: {}; SHA-256={}", jar.absolutePath, actualSha256)
        systemProperty("externalPluginJar", jar.absolutePath)
        systemProperty("externalPluginSha256", actualSha256)
    }
}
