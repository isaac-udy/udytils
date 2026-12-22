import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    id("udytils.publish")
}

// The project name `core` is also the name of the top-level :core project. Gradle identifies a
// project by group and name, so this group differs; the published coordinates do not use it.
group = "dev.isaacudy.udytils.build-report"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.kotlinx.serialization)
    implementation(libs.kotlinx.html)

    testImplementation(libs.kotlin.testJunit5)
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("sampleReport") {
    group = "verification"
    description = "Writes a report from sample failures to build/sample-report."
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("dev.isaacudy.udytils.buildreport.SampleReportKt")
    val output = layout.buildDirectory.dir("sample-report")
    outputs.dir(output)
    outputs.upToDateWhen { false }
    args(output.get().asFile.absolutePath)
}

mavenPublishing {
    pom {
        name.set("Udytils Build Report - Core")
        description.set("Turns the compile errors, test failures, architecture violations and snapshot differences of a failed build into Markdown, HTML and console reports.")
        inceptionYear.set("2026")
    }
}
