plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.allfiction.app"
    // Compose 1.13.x 는 Android API 37.1 이상으로 컴파일해야 합니다
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.allfiction.app"
        minSdk = 34          // Android 14 이상
        targetSdk = 37       // Android 17
        versionName = "0.6.0"
        // 버전 이름에서 자동 계산 (0.6.0 → 600). 덮어 설치하려면 항상 커져야 해요
        versionCode = versionName!!.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
        // GitHub Actions 가 빌드하면 저장소 이름(예: myid/all-fiction-app)이 들어가서 앱이 새 버전을 확인해요
        manifestPlaceholders["updateRepo"] = System.getenv("GITHUB_REPOSITORY") ?: ""
    }

    // 릴리스 서명: GitHub 비밀값(Secrets)에서 받은 고정 키. 없으면 디버그 키로 서명(로컬 테스트용)
    val releaseStore = System.getenv("ALLFICTION_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = releaseStore
                storePassword = System.getenv("ALLFICTION_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ALLFICTION_KEY_ALIAS")
                keyPassword = System.getenv("ALLFICTION_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // 릴리스 APK 크기 줄이기 (안 쓰는 코드·리소스 제거)
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

ksp {
    arg("room.generateKotlin", "true")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")

    // 로컬 DB (클립 상태 머신)
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // 게임 후 일괄 처리
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    // 렌더링 (하드웨어 인코딩 · 효과 · 오버레이)
    implementation("androidx.media3:media3-transformer:1.11.1")
    implementation("androidx.media3:media3-effect:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
}
