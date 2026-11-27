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
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        ivy {
            name = "Node.js"
            url = uri("https://nodejs.org/dist/")
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
    }
}

rootProject.name = "TServer"

include(
    "room-contract",
    "game-contract",
    "game-headless",
    "server-api",
    "server-runtime",
    "server-storage-jdbc",
    "server-web",
    "server-launcher",
    "plugin-room-commands",
    "plugin-room-messages",
    "plugin-unit-commands",
    "plugin-admin-panel",
    "plugin-auto-start",
    "plugin-fixed-teams",
    "plugin-entry-flow",
    "plugin-rwjs-identity",
    "plugin-rwjs-listing",
)
project(":plugin-room-commands").projectDir = file("plugins/room-commands")
project(":plugin-room-messages").projectDir = file("plugins/room-messages")
project(":plugin-unit-commands").projectDir = file("plugins/unit-commands")
project(":plugin-admin-panel").projectDir = file("plugins/admin-panel")
project(":plugin-auto-start").projectDir = file("plugins/auto-start")
project(":plugin-fixed-teams").projectDir = file("plugins/fixed-teams")
project(":plugin-entry-flow").projectDir = file("plugins/entry-flow")
project(":plugin-rwjs-identity").projectDir = file("plugins/rwjs-identity")
project(":plugin-rwjs-listing").projectDir = file("plugins/rwjs-listing")
