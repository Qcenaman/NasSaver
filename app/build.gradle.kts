plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.qcenaman.nassaver"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.qcenaman.nassaver"
        minSdk = 30
        targetSdk = 35
        versionCode = 12
        versionName = "0.10.0"
    }
    // One keystore for every build (PC and CI) so each new APK installs over the previous one without a reinstall.
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("app/debug.keystore")
            storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("debug") }
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    // Native libs stay extracted (and executable) in nativeLibraryDir: the Funnel helper runs from there.
    packaging { jniLibs.useLegacyPackaging = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

// The Tailscale Funnel helper (Go, tsnet) built as a static Linux binary per ABI and shipped as a native lib.
val tunnelDir = rootProject.file("tunnel")
val goExe = (findProperty("go.exe") as String?) ?: "go"
// ABI -> GOARCH, GOARM
val tunnelAbis = mapOf("arm64-v8a" to ("arm64" to ""), "armeabi-v7a" to ("arm" to "7"))
val tunnelTasks = tunnelAbis.map { (abi, arch) ->
    val out = file("src/main/jniLibs/$abi/libtsfunnel.so")
    tasks.register<Exec>("buildTunnel-$abi") {
        inputs.files(fileTree(tunnelDir) { include("*.go", "go.mod", "go.sum") }).withPropertyName("src")
        outputs.file(out)
        workingDir = tunnelDir
        environment("CGO_ENABLED", "0"); environment("GOOS", "linux"); environment("GOARCH", arch.first)
        if (arch.second.isNotEmpty()) environment("GOARM", arch.second)
        commandLine(goExe, "build", "-trimpath", "-ldflags=-s -w", "-o", out.absolutePath, ".")
        doFirst { out.parentFile.mkdirs() }
    }
}
val buildTunnel by tasks.registering { dependsOn(tunnelTasks) }
tasks.named("preBuild") { dependsOn(buildTunnel) }
