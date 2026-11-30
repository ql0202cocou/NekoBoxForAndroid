repositories {
    google()
    // Maven Central 的 Google 镜像排在前面：CI 发版跑在新 tag 上，读不到也写不进共享的 Gradle 缓存，
    // 每次都从头下载全部依赖，build 与 check 两个 job 并行请求时常被 Central 以 429 限流。
    // 镜像缺的（刚发布、尚未同步的）回退到 Central；内容由 gradle/verification-metadata.xml 逐个校验。
    // 根目录与 buildSrc 的 settings.gradle.kts 里，插件解析用同一个镜像
    maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
    mavenCentral()
    // material-about-library 只在 jitpack 有（Central 404）：用 exclusiveContent 锁到 jitpack，
    // 否则会先向上面的仓库逐个查询，Central 对这类请求同样会回 429，
    // Gradle 遇到 429 就停用整个仓库，解析随之失败。
    // 注意 zxing-lite（com.github.jenly1314）相反：只在 Central，jitpack 404，不能加进这里
    exclusiveContent {
        forRepository { maven(url = "https://jitpack.io") }
        filter {
            includeGroup("com.github.daniel-stoneuk")
        }
    }
}