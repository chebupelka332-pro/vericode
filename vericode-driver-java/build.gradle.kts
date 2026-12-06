dependencies {
    api(project(":vericode-spi"))
    implementation("fr.inria.gforge.spoon:spoon-core:11.1.0")
    implementation("net.jqwik:jqwik:1.9.2")
    implementation("org.junit.jupiter:junit-jupiter:5.11.4")
    implementation("org.junit.platform:junit-platform-launcher:1.11.4")
    implementation("org.pitest:pitest-entry:1.17.3")
    implementation("org.pitest:pitest-command-line:1.17.3")
    runtimeOnly("org.pitest:pitest-junit5-plugin:1.2.1")
}
