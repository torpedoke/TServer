pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.10.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "TServer"

include(
    "game-contract",
    "game-headless",
    "server-api",
    "server-runtime",
    "server-web",
    "server-launcher",
    "plugin-room-commands",
    "plugin-room-messages",
)
project(":plugin-room-commands").projectDir = file("plugins/room-commands")
project(":plugin-room-messages").projectDir = file("plugins/room-messages")
