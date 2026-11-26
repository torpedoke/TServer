plugins { id("tserver.kotlin-library") }

dependencies {
    compileOnly(project(":server-api"))
    testImplementation(project(":server-api"))
}

kotlin.sourceSets.test { kotlin.srcDir(rootProject.file("plugins/rwjs-test-fixtures")) }
