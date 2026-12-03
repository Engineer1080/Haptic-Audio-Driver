plugins {
    kotlin("jvm")
}
kotlin {
    jvmToolchain(17)
}
dependencies {
    testImplementation("junit:junit:4.13.2")
}
tasks.processResources {
    from(rootProject.file("LICENSE")) {
        into("META-INF")
        rename { "LICENSE-HAD" }
    }
}
