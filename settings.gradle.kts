import java.io.File

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

// Auto-configure Termux ARM64 native aapt2 even when invoked directly via `gradle`
run {
    val arch = System.getProperty("os.arch").orEmpty().lowercase()
    val termuxAapt2 = File("/data/data/com.termux/files/usr/bin/aapt2")
    if ((arch.contains("aarch64") || arch.contains("arm64")) && termuxAapt2.isFile && termuxAapt2.canExecute()) {
        val props = gradle.startParameter.projectProperties.toMutableMap()
        if (!props.containsKey("android.aapt2FromMavenOverride")) {
            props["android.aapt2FromMavenOverride"] = termuxAapt2.absolutePath
            gradle.startParameter.projectProperties = props
        }
        val cachesDir = File(System.getProperty("user.home").orEmpty(), ".gradle/caches")
        if (cachesDir.isDirectory) {
            cachesDir.listFiles()?.forEach { verDir ->
                val transforms = File(verDir, "transforms")
                if (transforms.isDirectory) {
                    transforms.listFiles()?.forEach { hashDir ->
                        val transformed = File(hashDir, "transformed")
                        if (transformed.isDirectory) {
                            transformed.listFiles()?.forEach { entry ->
                                if (entry.isDirectory && entry.name.startsWith("aapt2-") && entry.name.contains("linux")) {
                                    val cachedAapt2 = File(entry, "aapt2")
                                    if (cachedAapt2.isFile && cachedAapt2.length() != termuxAapt2.length()) {
                                        runCatching {
                                            termuxAapt2.copyTo(cachedAapt2, overwrite = true)
                                            cachedAapt2.setExecutable(true)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

rootProject.name = "Gemini-Flow-DNT"
include(":app")
