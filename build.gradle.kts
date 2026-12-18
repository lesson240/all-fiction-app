// AGP 9.x 는 Kotlin 을 내장 지원하므로 kotlin-android 플러그인은 필요 없습니다.
plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    // Room 코드 생성기 (KSP2 는 Kotlin 버전과 따로 버전이 매겨집니다)
    id("com.google.devtools.ksp") version "2.3.15" apply false
}
