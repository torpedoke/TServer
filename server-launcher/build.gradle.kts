plugins {
    id("tserver.application")
}

dependencies {
    implementation(project(":server-runtime"))
    implementation(project(":game-headless"))
}
