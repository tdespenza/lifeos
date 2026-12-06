plugins {
    application
}

repositories {
    mavenCentral()
}

val javafxPlatform = when {
    System.getProperty("os.name").startsWith("Mac") && System.getProperty("os.arch") == "aarch64" -> "mac-aarch64"
    System.getProperty("os.name").startsWith("Mac") -> "mac"
    System.getProperty("os.name").startsWith("Linux") && System.getProperty("os.arch") == "aarch64" -> "linux-aarch64"
    System.getProperty("os.name").startsWith("Linux") -> "linux"
    else -> "win"
}

dependencies {
    implementation("net.java.dev.jna:jna-platform:5.18.1")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.20.1")
    implementation("org.openjfx:javafx-controls:21.0.7:$javafxPlatform")
    implementation("org.openjfx:javafx-graphics:21.0.7:$javafxPlatform")
    implementation("org.openjfx:javafx-base:21.0.7:$javafxPlatform")
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
}

application {
    mainClass = "com.lifeos.desktop.DesktopLauncher"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val scratchHome = temporaryDir.resolve("home")
    doFirst { scratchHome.mkdirs() }
    systemProperty("user.home", scratchHome)
    val macJourney = providers.gradleProperty("lifeosMacDesktopJourney").getOrElse("false")
    systemProperty("lifeos.desktop.macJourney", macJourney)
    if (macJourney == "true") {
        workingDir(scratchHome)
        environment("HOME", scratchHome)
        environment("CFFIXED_USER_HOME", scratchHome)
        systemProperty("lifeos.desktop.testClasspath", sourceSets.test.get().runtimeClasspath.asPath)
        systemProperty("lifeos.desktop.macFixture", file("src/test/native/mac-desktop-fixture.c"))
        inputs.file("src/test/native/mac-desktop-fixture.c")
    }
}
