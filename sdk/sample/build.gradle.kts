plugins {
    id("com.android.application")
    kotlin("android")
}

base {
    archivesName.set("miMoe")
}

android {
    namespace = "st.moe.mimoe"
    compileSdk = 34

    defaultConfig {
        applicationId = "st.moe.mimoe"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = project.version.toString()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    testOptions {
        // 高清照的相位机是纯 Kotlin（不碰 Android），单测跑在纯 JVM 上
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":facade"))
    implementation(project(":ktx"))

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.9.0")
    // 2.8.0 起 LocalLifecycleOwner 迁到 androidx.lifecycle.compose，只有 compose-ui 1.7.0+
    // 才提供它；本工程 BOM 2024.06.00 是 compose-ui 1.6.8，必须留在 2.7.x。
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("io.coil-kt:coil-compose:2.6.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}

