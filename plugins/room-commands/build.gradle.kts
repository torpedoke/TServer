plugins {
    id("tserver.kotlin-library")
}

dependencies {
    compileOnly(project(":server-api"))
    testImplementation(project(":server-api"))
}
