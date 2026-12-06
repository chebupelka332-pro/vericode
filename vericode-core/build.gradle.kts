dependencies {
    api(project(":vericode-spi"))
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    runtimeOnly("org.slf4j:slf4j-nop:2.0.16")
}
