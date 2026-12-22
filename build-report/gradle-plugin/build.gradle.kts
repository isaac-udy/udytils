import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinJvm)
    id("udytils.publish")
    `java-gradle-plugin`
}

// See the comment in :build-report:core.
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
    implementation(project(":build-report:core"))

    testImplementation(libs.kotlin.testJunit5)
    testImplementation(gradleTestKit())
}

tasks.test {
    useJUnitPlatform()
    systemProperty("kotlinVersion", libs.versions.kotlin.get())
    systemProperty("junitVersion", libs.versions.junit4.get())
    systemProperty("testKitDirectory", layout.buildDirectory.dir("test-kit").get().asFile.absolutePath)
}

gradlePlugin {
    plugins {
        create("buildReport") {
            id = "dev.isaacudy.udytils.build-report"
            implementationClass = "dev.isaacudy.udytils.buildreport.gradle.BuildReportPlugin"
            displayName = "Udytils build report"
            description = "Writes one Markdown and HTML report of the failures of a build, and publishes the report to GitHub Actions."
        }
    }
}

mavenPublishing {
    pom {
        name.set("Udytils Build Report - Gradle plugin")
        description.set("Gradle plugin that collects the failures of a build and writes a Markdown, HTML and console report.")
        inceptionYear.set("2026")
    }
}
