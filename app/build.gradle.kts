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
        versionName = "0.8.2"
        // 버전 이름에서 자동 계산 (0.6.0 → 600). 덮어 설치하려면 항상 커져야 해요
        versionCode = versionName!!.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
        // GitHub Actions 가 빌드하면 저장소 이름(예: myid/all-fiction-app)이 들어가서 앱이 새 버전을 확인해요
        manifestPlaceholders["updateRepo"] = System.getenv("GITHUB_REPOSITORY") ?: ""
        // 음색 변환(onnxruntime)의 네이티브 라이브러리는 64비트 ARM 폰용만 넣어 APK 크기를 줄여요 (S23+·A24 모두 arm64)
        ndk { abiFilters += listOf("arm64-v8a") }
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
            // 0.6.1: 코드 줄이기(R8)를 끔. 0.6.0 릴리스 APK 가 실행 직후 꺼졌는데,
            // 같은 코드의 디버그 빌드는 정상이라 R8 이 필요한 코드를 지운 것으로 봄.
            // APK 는 조금 커지지만 안정성이 우선. 다시 켜려면 오류 화면의 내용으로 keep 규칙을 먼저 추가
            isMinifyEnabled = false
            isShrinkResources = false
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
    // 음색 변환 (OpenVoice V2 ONNX, 모델은 앱 안에서 처음 한 번 내려받음)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
