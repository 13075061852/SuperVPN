import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

// Select a single ABI for a small sideload APK. The default still supports both.
val nativeTargets = mapOf(
    "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android26"),
    "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi26"),
)
val requestedAbi = providers.gradleProperty("supervpn.abi").orNull
val architectures = requestedAbi?.let {
    require(it in nativeTargets) { "Unsupported supervpn.abi" }
    listOf(it)
} ?: nativeTargets.keys.toList()
val rustDir = rootProject.file("native")
val cargoOut = System.getenv("CARGO_TARGET_DIR")?.let { file(it) } ?: rustDir.resolve("target")
val rustLibs = layout.buildDirectory.dir("generated/rustJni/" + (requestedAbi ?: "universal"))
val ndkVersionForRust = "28.0.13004108"

android {
    ndkVersion = ndkVersionForRust
    sourceSets.getByName("main").jniLibs.srcDir(rustLibs)
    namespace = "app.supervpn.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.supervpn.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "0.3.6"
        ndk {
            abiFilters += architectures
        }
    }

    signingConfigs {
        if (keystoreProperties.getProperty("storeFile") != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Both libraries are stripped at source. Don't rewrite the pinned
            // sing-box binary with a different NDK's llvm-strip.
            keepDebugSymbols += setOf("**/libbox.so", "**/libsupervpn_state.so")
        }
    }
}

val rustBuilds = architectures.map { abi ->
    val (target, clang) = nativeTargets.getValue(abi)
    val platform = System.getProperty("os.name")
    val windows = platform.startsWith("Windows")
    val host = when {
        windows -> "windows-x86_64"
        platform.startsWith("Mac") -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    val ndk = System.getenv("ANDROID_NDK_HOME")?.let { file(it) }
        ?: androidComponents.sdkComponents.sdkDirectory.get().asFile.resolve("ndk/$ndkVersionForRust")
    val linker = ndk.resolve("toolchains/llvm/prebuilt/$host/bin/$clang-clang" + if (windows) ".cmd" else "")
    val prefix = "CARGO_TARGET_" + target.uppercase().replace('-', '_')
    val library = "libsupervpn_state.so"
    val destination = rustLibs.get().asFile.resolve("$abi/$library")
    tasks.register<Exec>("buildRust" + target.replace("-", "")) {
        inputs.files(rustDir.resolve("Cargo.toml"), rustDir.resolve("Cargo.lock"))
        inputs.dir(rustDir.resolve("src"))
        inputs.property("linker", linker.absolutePath)
        outputs.file(destination)
        workingDir(rustDir)
        environment("CARGO_TARGET_DIR", cargoOut.absolutePath)
        environment("${prefix}_LINKER", linker.absolutePath)
        environment("${prefix}_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
        commandLine("cargo", "build", "--release", "--locked", "--target", target)
        doLast {
            cargoOut.resolve("$target/release/$library").copyTo(destination, overwrite = true)
        }
    }
}
tasks.named("preBuild") { dependsOn(rustBuilds) }

// With -Psupervpn.hostJni, run the same JNI entry points in host tests.
providers.gradleProperty("supervpn.hostJni").orNull?.let { path ->
    tasks.withType<Test>().configureEach {
        inputs.files(fileTree(path) { include("*supervpn_state.*") })
        systemProperty("java.library.path", file(path).absolutePath)
        systemProperty("supervpn.requireNative", "true")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(files("libs/libbox.aar"))
    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
