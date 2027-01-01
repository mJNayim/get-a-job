import org.gradle.api.GradleException
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}
val allowExistingDebugSigner =
    (project.findProperty("allowExistingDebugSigner") as? String)?.toBoolean() == true
val isReleasePackagingTaskRequested = gradle.startParameter.taskNames.any { name ->
    Regex("""(assemble|bundle|package|sign).*release""", RegexOption.IGNORE_CASE).containsMatchIn(name)
}
val requiredKeystoreKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val validatedReleaseKeystoreFile = if (keystorePropsFile.exists()) {
    val missingKeys = requiredKeystoreKeys.filter { keystoreProps.getProperty(it).isNullOrBlank() }
    if (missingKeys.isNotEmpty()) {
        throw GradleException(
            "Invalid keystore.properties: missing required key(s): ${missingKeys.joinToString(", ")}. " +
                "See docs/SIGNING_CONFIG.md."
        )
    }
    val store = file(keystoreProps.getProperty("storeFile").trim())
    if (!store.exists()) {
        throw GradleException(
            "Invalid keystore.properties: configured storeFile does not exist (${store.name}). " +
                "See docs/SIGNING_CONFIG.md."
        )
    }
    store
} else {
    null
}
if (isReleasePackagingTaskRequested && validatedReleaseKeystoreFile == null && !allowExistingDebugSigner) {
    throw GradleException(
        "Production release signing is not configured: keystore.properties was not found in the project root. " +
            "Silent fallback to debug signing is disabled. Configure keystore.properties (see docs/SIGNING_CONFIG.md), " +
            "or pass -PallowExistingDebugSigner=true ONLY to build an upgrade-compatible APK for an existing " +
            "local install signed with SHA-256 776c5e043a6a023cb70dbb22aae2063788a979b7a5dab67724daea78b691fe9c."
    )
}

android {
    namespace = "com.getajob.tracker"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.getajob.tracker"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.3.4"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val ghOwner = (project.findProperty("githubRepoOwner") as? String).orEmpty().trim()
        val ghRepo = (project.findProperty("githubRepoName") as? String).orEmpty().trim()
        buildConfigField("String", "GITHUB_REPO_OWNER", "\"$ghOwner\"")
        buildConfigField("String", "GITHUB_REPO_NAME", "\"$ghRepo\"")
        buildConfigField(
            "String",
            "EXPECTED_SIGNER_SHA256",
            "\"9e048d4da4cc8ff1737e92b4cfc6bbacebccd8631830f7fc461d228574ddb28b\""
        )
    }

    androidResources {
        localeFilters += listOf("en")
    }

    val isBundleTaskRequested = gradle.startParameter.taskNames.any {
        it.contains("bundle", ignoreCase = true)
    }
    splits {
        abi {
            isEnable = !isBundleTaskRequested
            reset()
            // ARM64-only distribution (non-Play Store).
            include("arm64-v8a")
            isUniversalApk = false
        }
    }

    signingConfigs {
        if (validatedReleaseKeystoreFile != null) {
            create("release") {
                storeFile = validatedReleaseKeystoreFile
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            signingConfig = when {
                signingConfigs.findByName("release") != null -> signingConfigs.getByName("release")
                allowExistingDebugSigner -> signingConfigs.getByName("debug")
                else -> null
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            // Opt-in isolated side-by-side debug package: pass -PisolatedDebug=true
            // Never alters production applicationId or signing identity.
            val isolated = (project.findProperty("isolatedDebug") as? String)?.toBoolean() == true
            if (isolated) {
                applicationIdSuffix = ".debug"
                versionNameSuffix = "-debug"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Compress native .so libs (sqlcipher, tesseract, leptonica, etc.) inside split APKs:
            // ARM64 APK drops ~16.8 MB -> ~9.5 MB (-43%), ARMv7 drops ~13.1 MB -> ~8.8 MB (-33%).
            // Zero features/ABIs/OCR models removed; OS extracts .so libs on install.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE*",
                "META-INF/**/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/**/NOTICE*",
                "META-INF/DEPENDENCIES",
                "META-INF/*.version",
                "META-INF/native-image/**",
                "DebugProbesKt.bin",
                "kotlin/*.kotlin_builtins",
                "kotlin/**/*.kotlin_builtins"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.sqlite)
    implementation(libs.sqlcipher.android)

    implementation(libs.androidx.datastore.core)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.datastore.tink)
    implementation(libs.google.tink.android)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.play.services.auth)
    implementation(libs.play.services.mlkit.text.recognition)
    implementation(libs.tesseract4android)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
