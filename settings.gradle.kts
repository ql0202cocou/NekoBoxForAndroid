pluginManagement {
    repositories {
        // 插件本体经插件门户重定向到 Maven Central，同样先走镜像（见 gradle/repositories.gradle.kts）
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
    }
}

include(":app")
rootProject.name = "NB4A"
