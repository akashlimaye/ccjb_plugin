import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    // Reads the shared GitHub Copilot credential store (~/.config/github-copilot/auth.db).
    // slf4j is provided by the IntelliJ Platform, so it must not be bundled.
    implementation(libs.sqlite.jdbc) {
        exclude(group = "org.slf4j")
    }

    testImplementation(libs.junit)

    // IntelliJ Platform Gradle Plugin Dependencies Extension - read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin-dependencies-extension.html
    intellijPlatform {
        intellijIdea("2026.2.5.1")
        testFramework(TestFrameworkType.Platform)
    }
}
