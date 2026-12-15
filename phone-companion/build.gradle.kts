import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingProp(propKey: String, envKey: String): String? {
    return keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }
}

android {
    namespace = "com.projcast.phone"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.projcast.phone"
        minSdk = 28
        targetSdk = 35
        versionCode = 11
        versionName = "0.5.11"
    }

    signingConfigs {
        val storePath = signingProp("storeFile", "PROJCAST_KEYSTORE_PATH")
        val storePasswordVal = signingProp("storePassword", "PROJCAST_KEYSTORE_PASSWORD")
        val keyAliasVal = signingProp("keyAlias", "PROJCAST_KEY_ALIAS")
        val keyPasswordVal = signingProp("keyPassword", "PROJCAST_KEY_PASSWORD")
        if (storePath != null && storePasswordVal != null && keyAliasVal != null && keyPasswordVal != null) {
            create("release") {
                storeFile = rootProject.file(storePath)
                storePassword = storePasswordVal
                keyAlias = keyAliasVal
                keyPassword = keyPasswordVal
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.icons.extended)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
}

gradle.taskGraph.whenReady {
    val hasReleaseTask = allTasks.any { task ->
        task.project == project && task.name.contains("Release", ignoreCase = false)
    }
    if (hasReleaseTask && android.signingConfigs.findByName("release") == null) {
        throw org.gradle.api.GradleException(
            "Release signing is not configured. Create keystore.properties or set PROJCAST_KEYSTORE_* environment variables."
        )
    }
}
