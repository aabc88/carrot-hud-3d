package com.carrothud.app.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class UpdatePhase {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    ERROR,
}

data class AppUpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val statusText: String = "",
    val latestVersionName: String = "",
    val latestVersionCode: Int = 0,
    val releaseNotes: String = "",
    val apkUrl: String = "",
    val progress: Float = 0f,
    val downloadedApkPath: String? = null,
    val downloadedApkUrl: String? = null,
)

/**
 * Production in-app OTA updater supporting:
 *  1. Official 24/7 GitHub raw manifest (`ota/latest.json`) with automatic GitHub Releases API fallback
 *  2. Custom JSON manifest (`{"versionCode":4,"versionName":"1.3.1","apkUrl":"...","notes":"..."}`)
 *  3. GitHub Releases API or browser release URL (`github.com/<owner>/<repo>/releases...`)
 *  4. Direct `.apk` HTTPS/HTTP URL download & install via Android `FileProvider` on the main thread
 */
class AppUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow(AppUpdateState())
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    private var activeJob: Job? = null

    fun checkForUpdate(
        rawUrl: String,
        currentVersionCode: Int,
        currentVersionName: String,
        silent: Boolean = false,
    ) {
        val url = normalizeUpdateUrl(rawUrl)
        if (url == null) {
            if (!silent) {
                _state.value = AppUpdateState(
                    phase = UpdatePhase.ERROR,
                    statusText = "업데이트 주소(URL)가 비어 있습니다. [기본 공식 OTA 주소]를 눌러주세요.",
                )
            }
            return
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            // Direct .apk URL mode -> skip JSON check and allow immediate download!
            if (isDirectApkUrl(url)) {
                if (!silent) {
                    _state.value = AppUpdateState(
                        phase = UpdatePhase.UPDATE_AVAILABLE,
                        statusText = "APK 직접 설치 준비됨 (현재 v$currentVersionName)",
                        latestVersionName = "최신 APK",
                        latestVersionCode = currentVersionCode + 1,
                        apkUrl = url,
                    )
                }
                return@launch
            }

            if (!silent) {
                _state.value = AppUpdateState(
                    phase = UpdatePhase.CHECKING,
                    statusText = "최신 버전 확인 중...",
                )
            }

            val candidateUrls = buildList {
                add(url)
                if (url.equals(DEFAULT_OTA_MANIFEST_URL, ignoreCase = true)) {
                    add(FALLBACK_GITHUB_RELEASES_URL)
                }
            }

            var lastError: String? = null
            var parsedResult: ParsedManifest? = null

            for (candidate in candidateUrls) {
                try {
                    val fetchUrl = appendCacheBusterIfNeeded(candidate)
                    val req = Request.Builder()
                        .url(fetchUrl)
                        .header("Accept", "application/json")
                        .header("Cache-Control", "no-cache")
                        .header("User-Agent", "CarrotHUD-3D/$currentVersionName")
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastError = "서버 응답 오류 (HTTP ${resp.code})"
                            return@use
                        }
                        val body = resp.body?.string().orEmpty()
                        val parsed = parseManifest(body, baseUrl = candidate)
                        if (parsed != null && parsed.apkUrl.isNotBlank()) {
                            parsedResult = parsed
                        } else {
                            lastError = "업데이트 정보(JSON)에 APK 주소가 없습니다."
                        }
                    }
                    if (parsedResult != null) break
                } catch (e: Exception) {
                    lastError = e.message ?: "네트워크 오류"
                }
            }

            val parsed = parsedResult
            if (parsed == null) {
                if (!silent) {
                    _state.value = AppUpdateState(
                        phase = UpdatePhase.ERROR,
                        statusText = "확인 실패: ${lastError ?: "네트워크 오류"}",
                    )
                }
                return@launch
            }

            val isNewer = when {
                parsed.versionCode > 0 -> parsed.versionCode > currentVersionCode
                parsed.versionName.isNotBlank() ->
                    compareSemver(parsed.versionName, currentVersionName) > 0
                else -> true
            }
            if (isNewer) {
                _state.value = AppUpdateState(
                    phase = UpdatePhase.UPDATE_AVAILABLE,
                    statusText = "새 버전 v${parsed.versionName.ifBlank { "${parsed.versionCode}" }} 발견! 바로 업데이트할 수 있습니다.",
                    latestVersionName = parsed.versionName,
                    latestVersionCode = parsed.versionCode,
                    releaseNotes = parsed.notes,
                    apkUrl = parsed.apkUrl,
                )
            } else if (!silent) {
                _state.value = AppUpdateState(
                    phase = UpdatePhase.UP_TO_DATE,
                    statusText = "최신 버전입니다 (v$currentVersionName)",
                    latestVersionName = parsed.versionName,
                    latestVersionCode = parsed.versionCode,
                    releaseNotes = parsed.notes,
                    apkUrl = parsed.apkUrl,
                )
            }
        }
    }

    fun downloadAndInstall(context: Context, apkUrl: String) {
        val normalized = normalizeUpdateUrl(apkUrl) ?: return
        val appCtx = context.applicationContext
        val activityRef = WeakReference(context as? Activity)

        // Reuse already-downloaded APK ONLY if it matches the exact same URL and is a valid ZIP/APK!
        val cur = _state.value
        val existingPath = cur.downloadedApkPath
        if (cur.phase == UpdatePhase.READY_TO_INSTALL &&
            existingPath != null &&
            cur.downloadedApkUrl == normalized
        ) {
            val f = File(existingPath)
            if (isValidApkFile(f)) {
                scope.launch {
                    launchApkInstallerOnMain(activityRef, appCtx, f)
                }
                return
            }
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            _state.value = _state.value.copy(
                phase = UpdatePhase.DOWNLOADING,
                statusText = "APK 다운로드 시작 중...",
                progress = 0.02f,
                downloadedApkPath = null,
                downloadedApkUrl = null,
            )
            try {
                val req = Request.Builder()
                    .url(normalized)
                    .header("User-Agent", "CarrotHUD-3D-OTA")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        _state.value = _state.value.copy(
                            phase = UpdatePhase.ERROR,
                            statusText = "다운로드 실패 (HTTP ${resp.code})",
                        )
                        return@launch
                    }
                    val body = resp.body ?: throw IllegalStateException("빈 응답")
                    val total = body.contentLength()
                    val updateDir = File(appCtx.filesDir, "updates").apply { mkdirs() }
                    val tmpFile = File(updateDir, "carrothud-update.apk.part")
                    val outFile = File(updateDir, "carrothud-update.apk")

                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            val buf = ByteArray(32 * 1024)
                            var downloaded = 0L
                            var lastPct = -1
                            var lastReportedBytes = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0L) {
                                    val frac = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                    val pct = (frac * 100).toInt()
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        val mbDone = String.format(Locale.US, "%.1f", downloaded / (1024f * 1024f))
                                        val mbTotal = String.format(Locale.US, "%.1f", total / (1024f * 1024f))
                                        _state.value = _state.value.copy(
                                            progress = frac,
                                            statusText = "APK 다운로드 중... $pct% ($mbDone / $mbTotal MB)",
                                        )
                                    }
                                } else if (downloaded - lastReportedBytes >= 256 * 1024L) {
                                    lastReportedBytes = downloaded
                                    val mbDone = String.format(Locale.US, "%.1f", downloaded / (1024f * 1024f))
                                    val estFrac = (downloaded.toFloat() / (17f * 1024f * 1024f)).coerceIn(0.05f, 0.95f)
                                    _state.value = _state.value.copy(
                                        progress = estFrac,
                                        statusText = "APK 다운로드 중... $mbDone MB",
                                    )
                                }
                            }
                            output.flush()
                        }
                    }

                    if (!isValidApkFile(tmpFile)) {
                        tmpFile.delete()
                        _state.value = _state.value.copy(
                            phase = UpdatePhase.ERROR,
                            statusText = "다운로드된 파일이 올바른 APK가 아닙니다. (네트워크/주소 확인)",
                        )
                        return@launch
                    }

                    if (outFile.exists()) outFile.delete()
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }

                    _state.value = _state.value.copy(
                        phase = UpdatePhase.READY_TO_INSTALL,
                        progress = 1f,
                        downloadedApkPath = outFile.absolutePath,
                        downloadedApkUrl = normalized,
                        statusText = "다운로드 완료! 안드로이드 설치 화면을 엽니다...",
                    )
                    launchApkInstallerOnMain(activityRef, appCtx, outFile)
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    phase = UpdatePhase.ERROR,
                    statusText = "다운로드 오류: ${e.message ?: "네트워크 오류"}",
                )
            }
        }
    }

    private suspend fun launchApkInstallerOnMain(
        activityRef: WeakReference<Activity?>,
        appCtx: Context,
        apkFile: File,
    ) = withContext(Dispatchers.Main) {
        val act = activityRef.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
        val launchCtx: Context = act ?: appCtx

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !appCtx.packageManager.canRequestPackageInstalls()) {
            _state.value = _state.value.copy(
                phase = UpdatePhase.READY_TO_INSTALL,
                statusText = "'출처를 알 수 없는 앱 설치' 권한을 허용한 뒤 [지금 설치]를 다시 눌러주세요.",
            )
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${appCtx.packageName}"),
            ).apply {
                if (act == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { launchCtx.startActivity(permIntent) }
            return@withContext
        }

        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (act == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val launched = runCatching {
            launchCtx.startActivity(installIntent)
            true
        }.getOrElse { false }

        if (!launched) {
            @Suppress("DEPRECATION")
            val fallbackIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (act == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                launchCtx.startActivity(fallbackIntent)
            }.onFailure { e ->
                _state.value = _state.value.copy(
                    phase = UpdatePhase.ERROR,
                    statusText = "설치 화면 실행 실패: ${e.message}",
                )
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
    }

    internal data class ParsedManifest(
        val versionCode: Int,
        val versionName: String,
        val apkUrl: String,
        val notes: String,
    )

    companion object {
        const val DEFAULT_OTA_MANIFEST_URL =
            "https://raw.githubusercontent.com/aabc88/carrot-hud-3d/main/ota/latest.json"
        const val FALLBACK_GITHUB_RELEASES_URL =
            "https://api.github.com/repos/aabc88/carrot-hud-3d/releases/latest"
        const val PERMANENT_LATEST_APK_URL =
            "https://github.com/aabc88/carrot-hud-3d/releases/latest/download/CarrotHUD_3D.apk"

        /**
         * Auto-migrates dead local LAN/temporary URLs saved by older builds to the permanent public OTA endpoint.
         */
        fun migrateLegacyUpdateUrl(saved: String?): String {
            val t = saved?.trim().orEmpty()
            if (t.isEmpty()) return DEFAULT_OTA_MANIFEST_URL
            val lower = t.lowercase()
            val isLegacyDead = lower.contains("172.30.1.2:8090") ||
                lower.contains("litter.catbox.moe") ||
                lower.contains("127.0.0.1:8090")
            return if (isLegacyDead) DEFAULT_OTA_MANIFEST_URL else t
        }

        fun normalizeUpdateUrl(raw: String): String? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            val withScheme = if (t.startsWith("http://", true) || t.startsWith("https://", true)) t else "https://$t"
            // Auto-rewrite browser GitHub release page links -> GitHub Releases API (unless direct .apk download!)
            val rewritten = rewriteGitHubReleasePageUrl(withScheme)
            return try {
                val uri = URI(rewritten)
                if (uri.host.isNullOrBlank()) null else rewritten
            } catch (_: Exception) {
                null
            }
        }

        internal fun rewriteGitHubReleasePageUrl(url: String): String {
            if (isDirectApkUrl(url)) return url
            val m = Regex(
                """^https?://github\.com/([^/]+)/([^/]+)/releases(?:/latest|/tag/[^/]+)?/?$""",
                RegexOption.IGNORE_CASE,
            ).matchEntire(url)
            if (m != null) {
                return "https://api.github.com/repos/${m.groupValues[1]}/${m.groupValues[2]}/releases/latest"
            }
            return url
        }

        internal fun isDirectApkUrl(url: String): Boolean {
            val path = runCatching { URI(url).path ?: url }.getOrDefault(url)
            return path.lowercase().endsWith(".apk")
        }

        private fun appendCacheBusterIfNeeded(url: String): String {
            if (!url.contains("raw.githubusercontent.com", ignoreCase = true)) return url
            val sep = if (url.contains('?')) '&' else '?'
            return "${url}${sep}t=${System.currentTimeMillis() / 1000L}"
        }

        internal fun isValidApkFile(file: File): Boolean {
            if (!file.exists() || file.length() < 500_000L) return false
            val magic = ByteArray(4)
            return runCatching {
                FileInputStream(file).use { it.read(magic) == 4 } &&
                    magic[0] == 0x50.toByte() && // 'P'
                    magic[1] == 0x4B.toByte() && // 'K'
                    magic[2] == 0x03.toByte() &&
                    magic[3] == 0x04.toByte()
            }.getOrDefault(false)
        }

        internal fun parseManifest(body: String, baseUrl: String): ParsedManifest? {
            return runCatching {
                val obj = Json.parseToJsonElement(body) as? JsonObject ?: return null

                // Format 1: Custom simple manifest (`latest.json`)
                if ("apkUrl" in obj || "apk_url" in obj || "versionCode" in obj || "version_code" in obj) {
                    val vCode = obj["versionCode"]?.jsonPrimitive?.intOrNull
                        ?: obj["version_code"]?.jsonPrimitive?.intOrNull
                        ?: 0
                    val vName = (obj["versionName"]?.jsonPrimitive?.contentOrNull
                        ?: obj["version_name"]?.jsonPrimitive?.contentOrNull
                        ?: "").trim().removePrefix("v")
                    val rawApk = (obj["apkUrl"]?.jsonPrimitive?.contentOrNull
                        ?: obj["apk_url"]?.jsonPrimitive?.contentOrNull
                        ?: "").trim()
                    val resolvedApk = resolveRelativeUrl(baseUrl, rawApk)
                    val notes = (obj["notes"]?.jsonPrimitive?.contentOrNull
                        ?: obj["changelog"]?.jsonPrimitive?.contentOrNull
                        ?: "").trim()
                    return ParsedManifest(vCode, vName, resolvedApk, notes)
                }

                // Format 2: GitHub Releases API (`/releases/latest`)
                if ("tag_name" in obj && "assets" in obj) {
                    val tag = (obj["tag_name"]?.jsonPrimitive?.contentOrNull ?: "").trim().removePrefix("v")
                    val notes = (obj["body"]?.jsonPrimitive?.contentOrNull ?: "").trim().take(240)
                    val assets = obj["assets"] as? JsonArray
                    var apkUrl = ""
                    if (assets != null) {
                        for (el in assets) {
                            val asset = el as? JsonObject ?: continue
                            val dl = (asset["browser_download_url"]?.jsonPrimitive?.contentOrNull ?: "").trim()
                            if (dl.lowercase().endsWith(".apk")) {
                                apkUrl = dl
                                // Prefer versioned APK if multiple exist, otherwise take first .apk
                                if (tag.isNotBlank() && dl.contains(tag)) break
                            }
                        }
                    }
                    return ParsedManifest(0, tag, apkUrl, notes)
                }
                null
            }.getOrNull()
        }

        private fun resolveRelativeUrl(baseUrl: String, target: String): String {
            if (target.isEmpty()) return ""
            if (target.startsWith("http://", true) || target.startsWith("https://", true)) return target
            return runCatching { URI(baseUrl).resolve(target).toString() }.getOrDefault(target)
        }

        internal fun compareSemver(a: String, b: String): Int {
            val pa = a.removePrefix("v").split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val pb = b.removePrefix("v").split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val n = maxOf(pa.size, pb.size)
            for (i in 0 until n) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }
    }
}
