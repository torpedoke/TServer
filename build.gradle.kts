plugins {
    id("tserver.kotlin-library") apply false
    id("tserver.application") apply false
}

// 把插件开发所需的公共契约发布到本机 Maven 仓库，供 TS-Plugins 下的独立插件项目使用。
tasks.register("publishApi") {
    group = "publishing"
    description = "Publish room-contract and server-api to the local Maven repository for plugin projects."
    dependsOn(":room-contract:publishToMavenLocal", ":server-api:publishToMavenLocal")
}
