plugins {
    id("tserver.kotlin-library")
    application
}

application {
    applicationName = "tserver"
    mainClass.set("tserver.bootstrap.MainKt")
}

tasks.named<Zip>("distZip") {
    archiveBaseName.set("tserver")
}

tasks.register("runServer") {
    group = "application"
    description = "Start TServer."
    dependsOn(tasks.named("run"))
}

tasks.register("packageDistribution") {
    group = "distribution"
    description = "Package the server distribution."
    dependsOn(tasks.named("distZip"))
}
