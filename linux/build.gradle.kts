plugins {
    kotlin("jvm")
    application
}

version = rootProject.version

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":engine"))
    testImplementation("junit:junit:4.13.2")
}

application {
    applicationName = "had-linux"
    mainClass = "had.linux.MainKt"
}

val suppliedEvdev = providers.gradleProperty("hadEvdevBinary")
val evdevBinary = layout.buildDirectory.file("native/had-evdev")
val buildEvdev by tasks.registering(Exec::class) {
    val source = layout.projectDirectory.file("native/had_evdev.c")
    inputs.file(source)
    outputs.file(evdevBinary)
    val compiler = providers.environmentVariable("CC").orElse("cc")
    inputs.property("compiler", compiler)
    commandLine(compiler.get(), "-std=c17", "-O2", "-Wall", "-Wextra", "-Werror",
        source.asFile, "-o", evdevBinary.get().asFile)
    doFirst {
        evdevBinary.get().asFile.parentFile.mkdirs()
    }
}

distributions.main {
    distributionBaseName = "had-linux"
    contents {
        from(if (suppliedEvdev.isPresent) file(suppliedEvdev.get()) else files(evdevBinary).builtBy(buildEvdev)) {
            into("bin")
            rename { "had-evdev" }
            filePermissions { unix("755") }
        }
        from(rootProject.file("LICENSE"))
        from("README.md")
    }
}

tasks.distTar {
    compression = Compression.GZIP
    archiveExtension.set("tar.gz")
}
