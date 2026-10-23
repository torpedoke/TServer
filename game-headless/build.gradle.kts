plugins {
    id("tserver.kotlin-library")
}

dependencies {
    api(project(":game-contract"))
    implementation(libs.asm)
}
