import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

group = providers.gradleProperty("group").orElse("com.github.SoxiaLiSA").get()
version = providers.gradleProperty("version").orElse("3.3.0").get()

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
    withSourcesJar()
    withJavadocJar()
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(11)
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Emit real JVM default methods on interfaces (e.g. FirstPageHooks / NextPageHooks)
        // while keeping DefaultImpls bridges so 3.0.x compiled binaries and Java callers stay compatible.
        freeCompilerArgs.add("-Xjvm-default=all-compatibility")
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
}

publishing {
    publications {
        register<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "pixiv-premium-session"

            pom {
                name.set("pixiv-premium-session")
                description.set(
                    "Pure-JVM borrowed-account session lifecycle, token rotation durability, fair serial leasing, and bounded retry library.",
                )
                url.set("https://github.com/SoxiaLiSA/pixiv-premium-session")

                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
            }
        }
    }
}
