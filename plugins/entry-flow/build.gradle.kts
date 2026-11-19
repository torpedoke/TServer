plugins { id("tserver.kotlin-library") }

val publicSdk = files(rootProject.tasks.named("pluginSdkJar"))
dependencies {
    compileOnly(publicSdk)
    testImplementation(publicSdk)
}
