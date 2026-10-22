plugins {
    id("tserver.kotlin-library")
}

dependencies {
    api(project(":server-api"))
    implementation(project(":game-headless"))
}
