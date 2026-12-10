plugins {
    application
    id("com.gradleup.shadow")
}

application {
    mainClass.set("io.vericode.cli.VericodeCli")
}

dependencies {
    implementation(project(":vericode-core"))
    runtimeOnly(project(":vericode-driver-java"))
    testImplementation(project(":vericode-driver-java"))
    runtimeOnly(project(":vericode-driver-go"))
    testImplementation(project(":vericode-driver-go"))
    implementation("info.picocli:picocli:4.7.6")
}

tasks.shadowJar {
    archiveFileName.set("vericode-all.jar")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class", "META-INF/versions/*/module-info.class")
}

tasks.test {
    dependsOn(tasks.shadowJar)
}
