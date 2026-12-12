rootProject.name = "x-patches"

pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
    }
}

plugins {
    id("software.morphe.patches") version "2.3.0"
}

settings {
    extensions {
        defaultNamespace = "app.xpatches.extension"
    }
}
