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
    "plugin-unit-commands",
    "plugin-admin-panel",
    "plugin-search-withdraw-room",
    "plugin-search-withdraw-web",
)
project(":plugin-room-commands").projectDir = file("plugins/room-commands")
project(":plugin-room-messages").projectDir = file("plugins/room-messages")
project(":plugin-unit-commands").projectDir = file("plugins/unit-commands")
project(":plugin-admin-panel").projectDir = file("plugins/admin-panel")
project(":plugin-search-withdraw-room").projectDir = file("plugins/search-withdraw-room")
project(":plugin-search-withdraw-web").projectDir = file("plugins/search-withdraw-web")
