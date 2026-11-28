pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven {
            url = uri("https://github.com/arthenica/ffmpeg-kit/releases/download/maven")
            metadataSources {
                artifact()
            }
        }
    }
}

rootProject.name = "VideoGen"
include(":app")
