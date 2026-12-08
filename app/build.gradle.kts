import com.android.build.gradle.internal.cxx.configure.gradleLocalProperties
import org.jetbrains.dokka.gradle.engine.parameters.KotlinPlatform
import org.jetbrains.dokka.gradle.engine.parameters.VisibilityModifier
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.dokka)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
}

val javaTarget = JvmTarget.fromTarget(libs.versions.jvmTarget.get())

abstract class GenerateGitHashTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val headFile: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val headsDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val head = headFile.get().asFile

        val envSha = System.getenv("GITHUB_SHA")
        val hash = (if (!envSha.isNullOrBlank()) {
            envSha.trim().take(7)
        } else {
            try {
                if (head.exists()) {
                    val headContent = head.readText().trim()
                    if (headContent.startsWith("ref:")) {
                        val refPath = headContent.substring(5).trim()
                        val commitFile = File(head.parentFile, refPath)
                        if (commitFile.exists()) {
                            commitFile.readText().trim().take(7)
                        } else {
                            val packedFile = File(head.parentFile, "packed-refs")
                            if (packedFile.exists()) {
                                packedFile.readLines().firstOrNull { it.endsWith(refPath) }
                                    ?.split(' ')?.firstOrNull()?.trim()?.take(7) ?: ""
                            } else ""
                        }
                    } else {
                        headContent.take(7)
                    }
                } else ""
            } catch (_: Throwable) {
                ""
            }
        }).ifBlank {
            try {
                val gitProcess = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD")
                    .redirectErrorStream(true)
                    .start()
                val result = gitProcess.inputStream.bufferedReader().readText().trim().take(7)
                gitProcess.waitFor()
                result
            } catch (_: Throwable) {
                ""
            }
        }

        val outFile = outputDir.file("git-hash.txt").get().asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(hash)
    }
}

val generateGitHash = tasks.register<GenerateGitHashTask>("generateGitHash") {
    val gitDir = layout.projectDirectory.dir("../.git")

    headFile.set(gitDir.file("HEAD"))
    headsDir.set(gitDir.dir("refs/heads"))

    outputDir.set(layout.buildDirectory.dir("generated/git"))
}

fun getCommitCount(): Int {
    try {
        val out = providers.exec {
            commandLine("git", "rev-list", "--count", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
        val count = out.toIntOrNull()
        if (count != null && count > 0) return count
    } catch (_: Throwable) {}
    return 1
}

fun getAutoVersionName(): String {
    val env = providers.environmentVariable("APP_VERSION_NAME").orNull
        ?: providers.environmentVariable("RELEASE_TAG").orNull
        ?: providers.environmentVariable("GITHUB_REF_NAME").orNull?.takeIf { it.startsWith("v") || it.contains(".") }
    if (!env.isNullOrBlank()) {
        return env.removePrefix("v").trim()
    }

    try {
        val out = providers.exec {
            commandLine("git", "describe", "--tags", "--exact-match")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
        val clean = out.removePrefix("v")
        if (clean.isNotBlank()) {
            return clean
        }
    } catch (_: Throwable) {}

    // Normal sequential counting based on git commit count
    return getCommitCount().toString()
}

fun getAutoVersionCode(): Int {
    val envCode = providers.environmentVariable("APP_VERSION_CODE").orNull?.toIntOrNull()
    if (envCode != null && envCode > 0) return envCode
    // Monotonic sequential counting per commit; base 1000 ensures clean upgrade path over legacy releases
    return 1000 + getCommitCount()
}

android {
    @Suppress("UnstableApiUsage")
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // Looks like google likes to add metadata only they can read https://gitlab.com/IzzyOnDroid/repo/-/work_items/491
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

    androidComponents {
        onVariants { variant ->
            variant.sources.assets?.addGeneratedSourceDirectory(
                generateGitHash,
                GenerateGitHashTask::outputDir
            )
        }
    }

    androidResources {
        noCompress += listOf("bin", "tflite")
    }

    signingConfigs {
        create("prerelease") {
            val keystorePath = System.getenv("CS_KEYSTORE_PATH") ?: System.getenv("SIGNING_STORE_PATH")
            val runnerTempKeystore = File(System.getProperty("user.home") + "/work/_temp/keystore/").listFiles()?.firstOrNull()

            storeFile = when {
                !keystorePath.isNullOrBlank() && file(keystorePath).exists() -> file(keystorePath)
                runnerTempKeystore != null && runnerTempKeystore.exists() -> runnerTempKeystore
                rootProject.file("keystore/release.keystore").exists() -> rootProject.file("keystore/release.keystore")
                else -> null
            }
            val pwd = System.getenv("CS_KEYSTORE_PASSWORD") ?: System.getenv("SIGNING_STORE_PASSWORD")
            val alias = System.getenv("CS_KEY_ALIAS") ?: System.getenv("SIGNING_KEY_ALIAS")
            val keyPwd = System.getenv("CS_KEY_PASSWORD") ?: System.getenv("SIGNING_KEY_PASSWORD") ?: pwd

            if (storeFile != null && !pwd.isNullOrBlank() && !alias.isNullOrBlank()) {
                storePassword = pwd
                keyAlias = alias
                keyPassword = keyPwd
            } else {
                storeFile = null
            }
        }
    }


    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "com.lagradost.cloudstream3"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = getAutoVersionCode()
        versionName = getAutoVersionName()

        manifestPlaceholders["target_sdk_version"] = libs.versions.targetSdk.get()
        manifestPlaceholders["appLabel"] = "@string/app_name"
        manifestPlaceholders["playWithAppLabel"] = "@string/play_with_app_name"

        // Reads local.properties
        val localProperties = gradleLocalProperties(rootDir, project.providers)

        buildConfigField(
            "long",
            "BUILD_DATE",
            "${System.currentTimeMillis()}"
        )
        buildConfigField(
            "String",
            "SIMKL_CLIENT_ID",
            "\"" + (System.getenv("SIMKL_CLIENT_ID") ?: localProperties["simkl.id"]) + "\""
        )
        buildConfigField(
            "String",
            "SIMKL_CLIENT_SECRET",
            "\"" + (System.getenv("SIMKL_CLIENT_SECRET") ?: localProperties["simkl.secret"]) + "\""
        )
        buildConfigField(
            "String",
            "MAL_KEY",
            "\"" + (System.getenv("MAL_KEY") ?: localProperties["mal.key"]) + "\""
        )
        buildConfigField(
            "String",
            "ANILIST_KEY",
            "\"" + (System.getenv("ANILIST_KEY") ?: localProperties["anilist.key"]) + "\""
        )
        val ed25519PubKey = (System.getenv("ED25519_PUBLIC_KEY")
            ?: localProperties["ed25519.publicKey"]?.toString()
            ?: "").trim().filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        buildConfigField(
            "String",
            "ED25519_PUBLIC_KEY",
            "\"$ed25519PubKey\""
        )
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isDebuggable = false
            // Keep minification disabled so runtime plugins have full access to Kotlin stdlib,
            // coroutines, and framework dependencies without R8 class-stripping/NoClassDefFoundError.
            isMinifyEnabled = false
            isShrinkResources = false
            if (signingConfigs.names.contains("prerelease")) {
                signingConfig = signingConfigs.getByName("prerelease").takeIf { it.storeFile != null }
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions.add("state")
    productFlavors {
        create("stable") {
            dimension = "state"
            applicationIdSuffix = ".stable"
            manifestPlaceholders["appLabel"] = "@string/app_name"
            manifestPlaceholders["playWithAppLabel"] = "@string/play_with_app_name"
            if (signingConfigs.names.contains("prerelease")) {
                signingConfig = signingConfigs.getByName("prerelease").takeIf { it.storeFile != null }
            }
            buildConfigField("boolean", "IS_STABLE_BUILD", "true")
        }
        create("prerelease") {
            dimension = "state"
            applicationIdSuffix = ".beta"
            manifestPlaceholders["appLabel"] = "CSB"
            manifestPlaceholders["playWithAppLabel"] = "Play with CSB"
            if (signingConfigs.names.contains("prerelease")) {
                signingConfig = signingConfigs.getByName("prerelease").takeIf { it.storeFile != null }
            } else {
                logger.warn("No prerelease signing config!")
            }

            versionNameSuffix = "-PRE"
            buildConfigField("boolean", "IS_STABLE_BUILD", "false")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.toVersion(javaTarget.target)
        targetCompatibility = JavaVersion.toVersion(javaTarget.target)
    }

    java {
        // Use Java 17 toolchain even if a higher JDK runs the build.
        // We still use Java 8 for now which higher JDKs have deprecated.
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(libs.versions.jdkToolchain.get()))
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    packaging {
        jniLibs {
            // Enables legacy JNI packaging to compress native libs (.so) with DEFLATE,
            // restoring APK size from ~48.12MB back to ~41.77MB and ensuring compatibility
            // across all Android devices and custom ROM package installers.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/license.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/notice.txt",
                "META-INF/INDEX.LIST",
                "META-INF/**/*.version",
                "META-INF/*.version",
                "META-INF/**/LICENSE*",
                "META-INF/**/license*",
                "META-INF/**/NOTICE*",
                "META-INF/**/notice*",
                "META-INF/*.kotlin_module",
                "META-INF/version-control-info.textproto",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/gradle/incremental.annotation.processors",
                "DebugProbesKt.bin"
            )
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    namespace = "com.lagradost.cloudstream3"
}

dependencies {
    constraints {
        implementation(libs.json) {
            because("Patches CVE-2026-59171 / GHSA-ghc9-756g-vrcv unbounded numeric string DoS in NiceHttp")
        }
    }
    implementation(libs.json)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.core)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.ext.junit)
    androidTestImplementation(libs.instancio.core)
    androidTestImplementation(libs.junit.ktx)
    androidTestImplementation(libs.kotlin.test)

    // Android Core & Lifecycle
    implementation(libs.core.ktx)
    implementation(libs.activity.ktx)
    implementation(libs.annotation)
    implementation(libs.appcompat)
    implementation(libs.fragment.ktx)
    implementation(libs.bundles.lifecycle)
    implementation(libs.bundles.navigation)
    implementation(libs.kotlinx.collections.immutable)
    implementation(libs.kotlinx.serialization.json) // JSON Parser

    // Design & UI
    implementation(libs.preference.ktx)
    implementation(libs.material)
    implementation(libs.constraintlayout)

    // Core Utilities
    implementation(libs.guava)

    // Coil Image Loading
    implementation(libs.bundles.coil)

    // Media 3 (ExoPlayer)
    implementation(libs.bundles.media3)
    implementation(libs.video)

    // FFmpeg Decoding
    implementation(libs.bundles.nextlib)

    // Anime-db for filler
    implementation(libs.anime.db)

    // PlayBack
    implementation(libs.colorpicker) // Subtitle Color Picker
    implementation(libs.newpipeextractor) // For Trailers
    implementation(libs.juniversalchardet) // Subtitle Decoding

    // UI Stuff
    implementation(libs.shimmer) // Shimmering Effect (Loading Skeleton)
    implementation(libs.palette.ktx) // Palette for Images -> Colors
    implementation(libs.tvprovider)
    implementation(libs.overlappingpanels) // Gestures
    implementation(libs.biometric) // Fingerprint Authentication
    implementation(libs.previewseekbar.media3) // SeekBar Preview
    implementation(libs.qrcode.kotlin) // QR Code for PIN Auth on TV

    // Extensions & Other Libs
    implementation(libs.jsoup) // HTML Parser
    implementation(libs.ksoup) // HTML Parser
    implementation(libs.rhino) // Run JavaScript
    implementation(libs.safefile) // To Prevent the URI File Fu*kery
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio) // NIO Flavor Needed for NewPipeExtractor
    implementation(libs.conscrypt.android) // To Fix SSL Fu*kery on Android 9
    implementation(libs.jackson.module.kotlin) // JSON Parser
    implementation(libs.zipline)
    implementation(libs.tensorflow.lite) // On-Device AI NSFW Moderation (TensorFlow Lite)

    // Temp/deprecated; will be removed once extensions have time to migrate from using it
    implementation("com.google.code.gson:gson:2.11.0")
    // Deprecated; will be removed once extensions have time to migrate from using it
    implementation("me.xdrop:fuzzywuzzy:1.4.0")

    // Downloading & Networking
    implementation(libs.work.runtime.ktx)
    implementation(libs.nicehttp) // HTTP Lib

    implementation(libs.bundles.compose)
    debugImplementation(libs.compose.ui.tooling)
    implementation(libs.activity.compose)
    implementation(libs.kotlinx.io.core) // Logcat parser

    implementation(project(":library"))
    implementation(project(":shared"))
}

tasks.register<Jar>("androidSourcesJar") {
    archiveClassifier.set("sources")
    from(android.sourceSets.getByName("main").java.directories) // Full Sources
}

tasks.register<Copy>("copyJar") {
    dependsOn("build", ":library:jvmJar")
    from(
        "build/intermediates/compile_app_classes_jar/prereleaseDebug/bundlePrereleaseDebugClassesToCompileJar",
        "../library/build/libs"
    )
    into("build/app-classes")
    include("classes.jar", "library-jvm*.jar")
    // Remove the version
    rename("library-jvm.*.jar", "library-jvm.jar")
}

// Merge the app classes and the library classes into classes.jar
tasks.register<Jar>("makeJar") {
    // Duplicates cause hard to catch errors, better to fail at compile time.
    duplicatesStrategy = DuplicatesStrategy.FAIL
    dependsOn(tasks.getByName("copyJar"))
    from(
        zipTree("build/app-classes/classes.jar"),
        zipTree("build/app-classes/library-jvm.jar")
    )
    destinationDirectory.set(layout.buildDirectory)
    archiveBaseName = "classes"
}

tasks.withType<KotlinJvmCompile> {
    compilerOptions {
        jvmTarget.set(javaTarget)
        jvmDefault.set(JvmDefaultMode.ENABLE)
        optIn.addAll(
            "com.lagradost.cloudstream3.InternalAPI",
            "com.lagradost.cloudstream3.Prerelease",
        )
    }
}

dokka {
    moduleName = "App"
    dokkaSourceSets {
        configureEach {
            suppress = name != "prereleaseDebug"
            analysisPlatform = KotlinPlatform.JVM
            displayName = "JVM"
            documentedVisibilities(
                VisibilityModifier.Public,
                VisibilityModifier.Protected
            )

            sourceLink {
                localDirectory = file("..")
                remoteUrl("https://github.com/recloudstream/cloudstream/tree/master")
                remoteLineSuffix = "#L"
            }
        }
    }
}

// Gradle task to compile the Rust native core for all Android target architectures
tasks.register<Exec>("buildNativeCore") {
    description = "Compiles the Rust native core shared libraries (.so) using cargo ndk"
    group = "build"
    workingDir = file("../rust-core")
    commandLine(
        "cargo", "ndk",
        "-t", "armeabi-v7a",
        "-t", "arm64-v8a",
        "-t", "x86",
        "-t", "x86_64",
        "-o", "../app/src/main/jniLibs",
        "build", "--release"
    )
}

