plugins {
    kotlin("jvm") version "2.1.20"
    application
}

group = "io.github.vahid01"
version = "0.1.0"

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.hdrhistogram:HdrHistogram:2.2.2")

    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("io.github.vahid01.matching.MainKt")
    applicationDefaultJvmArgs = listOf("-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch")
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
}
