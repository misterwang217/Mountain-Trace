import java.util.Properties
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

val developmentApplicationId = providers.gradleProperty("shanji.applicationId").get()
val communityBaseUrl = providers.gradleProperty("shanji.communityBaseUrl").getOrElse("").let { value ->
    if (value.isEmpty()) "" else {
        val origin = URI(value)
        require(origin.scheme == "https" && !origin.host.isNullOrBlank() && origin.rawUserInfo == null &&
            origin.rawQuery == null && origin.rawFragment == null && origin.rawPath in setOf("", "/") &&
            origin.port in -1..65535 && origin.port != 0) { "Community URL must be an HTTPS origin" }
        URI("https", null, origin.host, origin.port, "/", null, null).toASCIIString()
    }
}
val amapKey = providers.gradleProperty("shanji.amapKey").orNull
    ?: rootProject.file("local.properties").takeIf { it.isFile }?.let { propertiesFile ->
        Properties().apply { propertiesFile.inputStream().use(::load) }
            .getProperty("AMAP_API_KEY")
    }
    ?: ""

val fieldTrialMode = providers.gradleProperty("shanji.fieldTrialMode").getOrElse("NONE")
require(fieldTrialMode in setOf("NONE", "THREE_POINT_START", "BEST_ACCURACY_15S", "ACCURACY_10M")) {
    "Unsupported field trial mode"
}
val fieldTrialAppLabel = when (fieldTrialMode) {
    "THREE_POINT_START" -> "山迹测试A·三点确认"
    "BEST_ACCURACY_15S" -> "山迹测试B·15秒观察"
    "ACCURACY_10M" -> "山迹测试C·10米筛选"
    else -> "山迹开发骨架"
}

android {
    namespace = developmentApplicationId
    compileSdk = 37

    defaultConfig {
        applicationId = developmentApplicationId
        minSdk = 26 // Provisional build baseline; confirm target-device support before release.
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-dev"
        manifestPlaceholders["AMAP_API_KEY"] = amapKey
        manifestPlaceholders["SHANJI_APP_LABEL"] = fieldTrialAppLabel
        buildConfigField("String", "FIELD_TRIAL_MODE", "\"$fieldTrialMode\"")
        buildConfigField("String", "COMMUNITY_BASE_URL", "\"$communityBaseUrl\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }

    sourceSets["test"].resources.directories.add(rootProject.file("../sandbox/track-v1/fixtures").absolutePath)
}

room { schemaDirectory("$projectDir/schemas") }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.amap.map.sdk)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    testImplementation(libs.robolectric)
}
