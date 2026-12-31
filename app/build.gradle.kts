plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Fewer make test builds faster: -PbokAbis=x86_64
val bokAbis = providers.gradleProperty("bokAbis").getOrElse("arm64-v8a,armeabi-v7a,x86_64,x86").split(",")

// The key and its passwords are never part of the repository. They come from the owner's
// ~/.gradle/gradle.properties or from the environment. Without them, as on the servers of
// F-Droid, the release is built without a signature.
val releaseKeystore = (providers.gradleProperty("tigrKeystoreFile").orNull ?: System.getenv("ANDROID_KEYSTORE_FILE"))
    ?.let { File(it) }?.takeIf { it.exists() }

android {
    namespace = "net.tigr.bok"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "29.0.14206865"

    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = releaseKeystore
                storePassword = providers.gradleProperty("tigrKeystorePassword").orNull
                    ?: System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = "bok"
                keyPassword = providers.gradleProperty("tigrKeyPassword").orNull
                    ?: System.getenv("ANDROID_KEY_PASSWORD")
                // Only version 3 allows to replace the key later without a new installation.
                enableV3Signing = true
            }
        }
    }

    // F-Droid reads the name and both versions from this text, so they have to be literals.
    // versionName is the tag of the release without its "v".
    defaultConfig {
        applicationId = "net.tigr.bok"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk.abiFilters += bokAbis
    }
    buildFeatures {
        compose = true
        aidl = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Needed for reproducible builds: no dependency list signed by Google, no Git state.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release").takeIf { releaseKeystore != null }
            vcsInfo.include = false
        }
        // Only for test/device/run.py: a debug build with a stand-in instead of the library. It
        // carries no traffic. TODO: remove, see FakeBok.kt.
        create("standin") {
            initWith(getByName("debug"))
            matchingFallbacks += "debug"
            versionNameSuffix = "-standin"
        }
    }
    sourceSets {
        for (name in listOf("debug", "release")) {
            getByName(name).kotlin.directories.add("src/library/kotlin")
        }
    }
    externalNativeBuild.ndkBuild.path = file("src/library/cpp/Android.mk")
    lint {
        warningsAsErrors = false
        abortOnError = true
    }
}

// F-Droid finds the published file by its name.
base.archivesName = "bok-${android.defaultConfig.versionName}"

val bokDirectory = rootDir.resolve("bok")

// Another version of Go gives other libraries, so a published app can only be reproduced with this one.
val goVersion = "go1.27.5"
val goFound = providers.exec { commandLine("go", "env", "GOVERSION") }.standardOutput.asText.map { it.trim() }

// The version of Bok as the app shows it, for example 1.0.0-1bf676debde6. The number comes from a file and not from
// a tag, because a copy of the repository can lack the tags. The length of a hash that Git shortens depends on the copy.
val bokVersion = providers.exec {
    commandLine("git", "-C", bokDirectory.path, "describe", "--always", "--abbrev=40", "--dirty", "--exclude=*")
}.standardOutput.asText.zip(providers.fileContents(layout.projectDirectory.file("../bok/debian/changelog")).asText) { git, changelog ->
    val number = Regex("^bok \\(([0-9.]+)\\)").find(changelog)?.groupValues?.get(1) ?: error("no version in bok/debian/changelog")
    val dirty = if (git.trim().endsWith("-dirty")) "-dirty" else ""
    "$number-${git.take(12)}$dirty"
}

val buildBok = tasks.register<Exec>("buildBok") {
    description = "Builds the Bok library for Android. Needs Go, make, patch and Perl."
    // Gradle can store only local values for the next build.
    val abis = bokAbis
    val version = bokVersion
    val directory = bokDirectory
    val wanted = goVersion
    val found = goFound
    val ndk = androidComponents.sdkComponents.ndkDirectory.map { it.asFile.path }
    inputs.files(fileTree(bokDirectory) { exclude("build", "vendor", ".git") })
    inputs.property("abis", abis)
    inputs.property("version", version)
    inputs.property("go", found)
    inputs.property("ndk", ndk)
    outputs.dir(bokDirectory.resolve("build/android"))
    workingDir = bokDirectory
    executable = "make"
    doFirst {
        // Git would otherwise answer for the repository around it.
        check(directory.resolve(".git").exists()) { "bok is missing, run: git submodule update --init" }
        check(found.get() == wanted) { "Go is ${found.get()}, but this app is built with $wanted, see app/build.gradle.kts" }
    }
    argumentProviders.add {
        listOf("android", "NDK=${ndk.get()}", "ABIS=${abis.joinToString(" ")}", "BOK_VERSION=${version.get()}")
    }
}
tasks.configureEach {
    if (name.startsWith("configureNdkBuild")) dependsOn(buildBok)
}

abstract class CopyLicences : DefaultTask() {
    @get:InputFile
    abstract val from: RegularFileProperty

    @get:OutputDirectory
    abstract val into: DirectoryProperty

    @TaskAction
    fun copy() {
        from.get().asFile.copyTo(into.file("bok-licences.txt").get().asFile, overwrite = true)
    }
}

// The licences of the library and of everything it contains have to be part of the app.
val bokLicences = tasks.register<CopyLicences>("bokLicences") {
    dependsOn(buildBok)
    from = bokDirectory.resolve("build/android/LICENCES.txt")
}
androidComponents {
    // The stand-in needs no native code.
    onVariants(selector().withBuildType("standin")) { it.packaging.jniLibs.excludes.add("**/libbok*.so") }
    for (type in listOf("debug", "release")) {
        onVariants(selector().withBuildType(type)) {
            it.sources.assets?.addGeneratedSourceDirectory(bokLicences, CopyLicences::into)
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
}
