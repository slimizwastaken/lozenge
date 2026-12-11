plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.chaquo.python")
}

val releaseSigningValues = mapOf(
    "LOZENGE_RELEASE_STORE_FILE" to providers.environmentVariable("LOZENGE_RELEASE_STORE_FILE").orNull,
    "LOZENGE_RELEASE_STORE_PASSWORD" to providers.environmentVariable("LOZENGE_RELEASE_STORE_PASSWORD").orNull,
    "LOZENGE_RELEASE_KEY_ALIAS" to providers.environmentVariable("LOZENGE_RELEASE_KEY_ALIAS").orNull,
    "LOZENGE_RELEASE_KEY_PASSWORD" to providers.environmentVariable("LOZENGE_RELEASE_KEY_PASSWORD").orNull
)
val hasReleaseSigningValues = releaseSigningValues.values.any { !it.isNullOrBlank() }
val hasCompleteReleaseSigningValues = releaseSigningValues.values.all { !it.isNullOrBlank() }
check(!hasReleaseSigningValues || hasCompleteReleaseSigningValues) {
    "Release signing requires LOZENGE_RELEASE_STORE_FILE, LOZENGE_RELEASE_STORE_PASSWORD, " +
        "LOZENGE_RELEASE_KEY_ALIAS, and LOZENGE_RELEASE_KEY_PASSWORD."
}

android {
    namespace = "io.github.slimizwastaken.lozenge"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.slimizwastaken.lozenge"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { compose = true }
    if (hasReleaseSigningValues) {
        signingConfigs {
            create("lozengeRelease") {
                storeFile = file(checkNotNull(releaseSigningValues["LOZENGE_RELEASE_STORE_FILE"]))
                storePassword = checkNotNull(releaseSigningValues["LOZENGE_RELEASE_STORE_PASSWORD"])
                keyAlias = checkNotNull(releaseSigningValues["LOZENGE_RELEASE_KEY_ALIAS"])
                keyPassword = checkNotNull(releaseSigningValues["LOZENGE_RELEASE_KEY_PASSWORD"])
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigningValues) {
                signingConfig = signingConfigs.getByName("lozengeRelease")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val generatedPythonCore = layout.buildDirectory.dir("generated/pythonCore")
val upstreamPythonCore = rootProject.layout.projectDirectory.dir("nicotine-plus/pynicotine")
val verifyPythonCore by tasks.registering {
    doLast {
        check(upstreamPythonCore.file("__init__.py").asFile.isFile) {
            "Nicotine+ submodule missing. Run: git submodule update --init --recursive"
        }
    }
}
val preparePythonCore by tasks.registering(Sync::class) {
    val patchFiles = rootProject.fileTree("patches") { include("*.patch") }
    dependsOn(verifyPythonCore)
    from(upstreamPythonCore) {
        into("pynicotine")
        exclude("gtkgui/**", "tests/**", "**/__pycache__/**", "**/*.pyc")
    }
    into(generatedPythonCore)
    inputs.files(patchFiles)
    doFirst {
        delete(generatedPythonCore)
    }
    doLast {
        for (patchFile in patchFiles.files.sortedBy { it.name }) {
            check(patchFile.name.matches(Regex("[0-9]+.*\\.patch"))) { "Patch must be numbered: ${patchFile.name}" }
            val process = ProcessBuilder("patch", "--batch", "--forward", "-p1", "-i", patchFile.absolutePath)
                .directory(generatedPythonCore.get().asFile).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { "Failed to apply ${patchFile.name}:\n$output" }
            logger.lifecycle(output.trimEnd())
        }
    }
}

chaquopy {
    defaultConfig { version = "3.14" }
    sourceSets.getByName("main").srcDir(generatedPythonCore)
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("PythonSources") }.configureEach {
    dependsOn(preparePythonCore)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3:1.5.0-alpha01")
    implementation("androidx.datastore:datastore-tink:1.3.0")
}
