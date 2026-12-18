# ALL Fiction R8 규칙
# Room·WorkManager·Media3·Compose 는 자체 consumer 규칙을 포함합니다.
# WorkManager 가 리플렉션으로 만드는 Worker 생성자 보존 (안전용)
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
# 디버깅용 줄 번호
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
