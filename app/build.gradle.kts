plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "ru.zavod.naryadfoto"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "ru.zavod.naryadfoto"
        minSdk = 26
        targetSdk = 35
        // номер сборки поднимаем на каждом новом APK — он виден на экране «ИИ-модель»
        versionCode = 27
        versionName = "1.0"
        // ИИ-библиотека (llama.cpp) собрана только под 64-бит ARM — это современные телефоны
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        // номер сборки проникает в нативный код: заголовок каждого прогона
        // журнала помечен сборкой — иначе прогоны старого и нового APK в одном
        // журнале неотличимы (19.11: отчёт пришёл со старой сборки, отличить
        // удалось только по поведению кода)
        externalNativeBuild {
            cmake {
                arguments += "-DNARYAD_VERSION_CODE=${versionCode}"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        jvmToolchain(17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.navigation:navigation-compose:2.8.2")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.google.android.material:material:1.12.0")

    // CameraX — съёмка
    implementation("androidx.camera:camera-core:1.3.4")
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("androidx.concurrent:concurrent-futures-ktx:1.1.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Room — метаданные нарядов и фото
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Загрузка картинок из локальных файлов
    implementation("io.coil-kt:coil-compose:2.7.0")
}
