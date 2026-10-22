plugins {
    `kotlin-dsl`
}

dependencies {
    implementation(libs.kotlin.gradle.plugin)
}

dependencyLocking {
    lockAllConfigurations()
}
