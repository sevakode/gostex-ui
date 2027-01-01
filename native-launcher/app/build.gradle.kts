import java.security.MessageDigest
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}
val androidVersionFile = providers.gradleProperty("gostex.androidVersionFile").orElse("version.properties")
val releaseVersion = Properties().apply { rootProject.file(androidVersionFile.get()).inputStream().use { load(it) } }
val torrServerBundle = providers.gradleProperty("gostex.torrServerBundle").orNull?.let { rootProject.file(it) }
val whisperBundle = providers.gradleProperty("gostex.whisperBundle").orNull?.let { rootProject.file(it) }
android {
    namespace = "tv.orbit.shield"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "tv.orbit.shield"
        minSdk = 28
        targetSdk = 36
        versionCode = releaseVersion.getProperty("code").toInt()
        versionName = releaseVersion.getProperty("name")
        buildConfigField("boolean", "LOCAL_WHISPER", (whisperBundle != null).toString())
    }
    buildFeatures { compose = true; buildConfig = true }
    whisperBundle?.let { voice ->
        sourceSets.getByName("main") {
            jniLibs.srcDir(voice.resolve("jniLibs"))
            assets.srcDir(voice.resolve("assets"))
        }
        // AssetManager can map the model directly, with no extraction or Java byte array.
        androidResources.noCompress += "bin"
    }
    torrServerBundle?.let { bundle ->
        sourceSets.getByName("main") {
            jniLibs.srcDir(bundle.resolve("jniLibs"))
            assets.srcDir(bundle.resolve("assets"))
        }
        packaging.jniLibs {
            // The separately executed program needs a real file in nativeLibraryDir.
            useLegacyPackaging = true
            keepDebugSymbols.add("**/libgostex_torrserver.so")
        }
    }
    signingConfigs {
        // CI supplies the same verified keystore as the existing SHIELD installation.
        // An explicit path avoids a runner's unrelated automatically generated debug key.
        getByName("debug") {
            providers.environmentVariable("GOSTEX_ANDROID_KEYSTORE").orNull?.let { storeFile = file(it) }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Keep this personal installation's existing signing identity and data.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
whisperBundle?.let { dir ->
    val model = dir.resolve("assets/voice/tiny.bin")
    val library = dir.resolve("jniLibs/arm64-v8a/libgostex_whisper.so")
    val verify = tasks.register("verifyWhisperBundle") {
        inputs.files(model, library)
        doLast {
            val hash = MessageDigest.getInstance("SHA-256")
            model.inputStream().use { source ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            check(library.isFile && library.length() > 0 && hash.digest().joinToString("") { "%02x".format(it) }
                == "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7") {
                "Invalid Whisper bundle. Run tools/release/prepare_whisper.py."
            }
        }
    }
    tasks.named("preBuild") { dependsOn(verify) }
}
torrServerBundle?.let { bundle ->
    val executable = bundle.resolve("jniLibs/arm64-v8a/libgostex_torrserver.so")
    val license = bundle.resolve("assets/third-party/torrserver/LICENSE.txt")
    val sourceNotice = bundle.resolve("assets/third-party/torrserver/SOURCE.txt")
    val verifyTorrServerBundle = tasks.register("verifyTorrServerBundle") {
        inputs.files(executable, license, sourceNotice)
        doLast {
            check(executable.length() in 1L..(100L * 1024 * 1024) && license.length() in 1L..65536L &&
                sourceNotice.length() in 1L..8192L) {
                "Incomplete TorrServer bundle. Run tools/release/package_torrserver.py build."
            }
            val hash = MessageDigest.getInstance("SHA-256")
            executable.inputStream().buffered().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            val sha256 = hash.digest().joinToString("") { "%02x".format(it) }
            val notice = sourceNotice.readLines()
            check(sha256 != "f32b80f0c428c25d7d91c8bd22ac0d13f6c6ff35b38da42a38aa2fadfa4bc31a" &&
                notice.firstOrNull() == "TorrServer MatriX.151-gostex.1" && "Executable SHA-256: $sha256" in notice) {
                "TorrServer APK requires the verified, strictly authenticated GOSTEX build."
            }
        }
    }
    tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyTorrServerBundle) }
}
dependencies {
    implementation(project(":release-runtime"))
    implementation("com.github.junrar:junrar:8.1.2")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.10")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.12.1")
    implementation("androidx.compose.foundation:foundation:1.12.1")
    implementation("androidx.compose.animation:animation:1.12.1")
    implementation("androidx.tv:tv-material:1.1.0")
}
