package com.allfiction.app.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * PC 없이 업데이트: GitHub Actions 가 만든 Releases 의 최신 APK 를 받아 PackageInstaller 로 설치.
 * 저장소 이름은 빌드할 때 GitHub 가 넣어 줘요 (manifest meta-data "allfiction.updateRepo").
 * 같은 릴리스 서명 키로 만든 APK 만 덮어 설치돼요 (안드로이드가 서명을 검사).
 */
class AppUpdater(private val context: Context) {

    data class Release(val version: String, val apkUrl: String, val apkName: String, val sizeBytes: Long, val sha256: String?, val notes: String)

    data class State(
        val repo: String = "",
        val checking: Boolean = false,
        val latest: Release? = null,
        val available: Boolean = false,
        val downloadedPct: Int = -1,
        val message: String? = null,
        val lastCheckMs: Long = 0,
    )

    companion object {
        private const val TAG = "AppUpdater"
        const val ACTION_INSTALL_RESULT = "com.allfiction.app.UPDATE_INSTALL_RESULT"
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        /** "0.10.2" 같은 버전을 숫자로 비교 */
        fun isNewer(remote: String, current: String): Boolean {
            fun parts(v: String) = v.trim().removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
            val a = parts(remote); val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }

    private val prefs = context.getSharedPreferences("app_update", Context.MODE_PRIVATE)

    /** 빌드 때 박힌 저장소 (예: myid/all-fiction-app). 로컬 Android Studio 빌드면 비어 있음 */
    val repo: String by lazy {
        runCatching {
            context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData?.getString("allfiction.updateRepo").orEmpty()
        }.getOrDefault("").trim()
    }

    private fun currentVersion(): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "" }.getOrDefault("")

    private fun update(f: (State) -> State) { _state.value = f(_state.value.copy(repo = repo)) }

    /** 6시간에 한 번만 자동 확인 (홈 화면을 열 때) */
    suspend fun autoCheck() {
        if (repo.isBlank()) { update { it }; return }
        if (System.currentTimeMillis() - prefs.getLong("last_check", 0) < 6 * 3600_000L) {
            update { it.copy(lastCheckMs = prefs.getLong("last_check", 0)) }
            return
        }
        check()
    }

    suspend fun check(): Release? {
        if (repo.isBlank()) {
            update { it.copy(message = "이 앱은 PC 에서 직접 빌드돼서 자동 업데이트 주소가 없어요. GitHub 에서 받은 APK 로 한 번 설치해 주세요.") }
            return null
        }
        update { it.copy(checking = true, message = null) }
        return runCatching { fetchLatest() }
            .onSuccess { r ->
                val now = System.currentTimeMillis()
                prefs.edit().putLong("last_check", now).apply()
                val newer = r != null && isNewer(r.version, currentVersion())
                update {
                    it.copy(
                        checking = false, latest = r, available = newer, lastCheckMs = now,
                        message = when {
                            r == null -> "아직 올라온 릴리스가 없어요."
                            newer -> "새 버전 v${r.version} 이 있어요."
                            else -> "최신 버전이에요 (v${currentVersion()})."
                        },
                    )
                }
            }
            .onFailure { e ->
                Log.w(TAG, "check failed", e)
                update { it.copy(checking = false, message = "확인 실패: ${e.message}") }
            }
            .getOrNull()
    }

    private suspend fun fetchLatest(): Release? = withContext(Dispatchers.IO) {
        val conn = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            connectTimeout = 15_000; readTimeout = 20_000
        }
        try {
            when (conn.responseCode) {
                404 -> return@withContext null
                in 200..299 -> Unit
                else -> error("GitHub 응답 ${conn.responseCode}")
            }
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val assets = o.optJSONArray("assets") ?: return@withContext null
            var apk: JSONObject? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) { apk = a; break }
            }
            apk ?: return@withContext null
            Release(
                version = o.optString("tag_name").removePrefix("v"),
                apkUrl = apk.getString("browser_download_url"),
                apkName = apk.getString("name"),
                sizeBytes = apk.optLong("size"),
                sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
                notes = o.optString("body"),
            )
        } finally { conn.disconnect() }
    }

    /** 받아서 설치 화면 띄우기 */
    suspend fun downloadAndInstall() {
        val r = _state.value.latest?.takeIf { _state.value.available } ?: check()?.takeIf { _state.value.available } ?: return
        if (!context.packageManager.canRequestPackageInstalls()) {
            update { it.copy(message = "‘이 출처 허용’을 켜고 돌아와서 다시 눌러 주세요.") }
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            return
        }
        val apk = runCatching { download(r) }.getOrElse { e ->
            update { it.copy(downloadedPct = -1, message = "다운로드 실패: ${e.message}") }
            return
        }
        update { it.copy(downloadedPct = 100, message = "설치 화면을 여는 중…") }
        runCatching { install(apk) }.onFailure { e ->
            update { it.copy(downloadedPct = -1, message = "설치 실패: ${e.message}") }
        }
    }

    private suspend fun download(r: Release): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "update").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "update.apk")
        var url = URL(r.apkUrl)
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 30_000
            }
            val code = conn.responseCode
            if (code in 300..399 && hops++ < 5) {
                url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue
            }
            if (code !in 200..299) error("HTTP $code")
            break
        }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: r.sizeBytes
        val md = MessageDigest.getInstance("SHA-256")
        try {
            conn.inputStream.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L; var lastPct = -1
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); md.update(buf, 0, n); done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != lastPct) { lastPct = pct; update { it.copy(downloadedPct = pct, message = "받는 중 $pct%") } }
                    }
                }
            }
        } finally { conn.disconnect() }
        r.sha256?.let { want ->
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (!got.equals(want, ignoreCase = true)) { out.delete(); error("파일 검증(SHA-256) 실패") }
        }
        out
    }

    private suspend fun install(apk: File) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { o ->
                apk.inputStream().use { it.copyTo(o) }
                session.fsync(o)
            }
            // 결과를 앱 화면(MainActivity)으로 받음: 설치 확인 창을 화면에서 직접 띄워야
            // 최신 안드로이드의 '백그라운드에서 화면 띄우기 제한'에 걸리지 않아요
            val pi = PendingIntent.getActivity(
                context, id,
                Intent(context, com.allfiction.app.MainActivity::class.java)
                    .setAction(ACTION_INSTALL_RESULT)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(pi.intentSender)
        }
    }

    /** MainActivity 가 받은 설치 결과 처리. 사용자 확인이 필요하면 [activity] 에서 확인 창을 띄움 */
    fun handleResultIntent(activity: android.app.Activity, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            if (confirm == null) {
                onResult(PackageInstaller.STATUS_FAILURE, "설치 확인 화면을 찾지 못했어요")
                return
            }
            update { it.copy(message = "설치 확인 창에서 ‘업데이트’를 눌러 주세요.") }
            runCatching { activity.startActivity(confirm) }
                .onFailure { onResult(PackageInstaller.STATUS_FAILURE, "설치 확인 화면을 열 수 없어요: ${it.message}") }
            return
        }
        onResult(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }

    internal fun onResult(status: Int, msg: String?) {
        val text = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "업데이트 완료"
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                "서명이 달라 덮어 설치할 수 없어요. PC 로 설치했던 앱이면 한 번만 지우고 GitHub 의 APK 로 설치해 주세요."
            PackageInstaller.STATUS_FAILURE_ABORTED -> "설치가 취소됐어요. 계속 안 되면 GitHub Releases 에서 APK 를 직접 받아 설치해 주세요."
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "폰이 설치를 막았어요. 삼성 ‘자동 차단’이 켜져 있으면 잠깐 끄거나, GitHub Releases 의 APK 로 설치해 주세요."
            PackageInstaller.STATUS_FAILURE_STORAGE -> "저장 공간이 부족해요."
            else -> "설치 실패: ${msg ?: status}"
        }
        update { it.copy(downloadedPct = -1, message = text) }
        if (status != PackageInstaller.STATUS_SUCCESS) Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
}

/** PackageInstaller 결과 받기: 사용자 확인이 필요하면 설치 확인 화면을 띄움 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) ?: return
            context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        AppUpdater(context.applicationContext).onResult(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
