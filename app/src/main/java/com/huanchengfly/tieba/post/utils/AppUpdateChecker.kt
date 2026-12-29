package com.huanchengfly.tieba.post.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huanchengfly.tieba.post.BuildConfig
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.toastShort
import com.huanchengfly.tieba.post.ui.common.theme.compose.ExtendedTheme
import com.huanchengfly.tieba.post.ui.widgets.compose.AlertDialog
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogNegativeButton
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogPositiveButton
import com.huanchengfly.tieba.post.ui.widgets.compose.DialogState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
)

sealed interface UpdateCheckResult {
    data class Available(val release: AppReleaseInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Error(val throwable: Throwable) : UpdateCheckResult
}

object AppUpdateChecker {
    private const val RELEASES_API_URL =
        "https://api.github.com/repos/FunnyVamp404/TiebaLitePlus/releases?per_page=5"
    private const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val RETRY_INTERVAL_MS = 6L * 60L * 60L * 1000L

    private val checkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkMutex = Mutex()
    private var inFlight: Deferred<UpdateCheckResult>? = null

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    suspend fun checkForUpdate(
        context: Context,
        isManual: Boolean,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val prefs = context.applicationContext.appPreferences
        val check = checkMutex.withLock {
            inFlight?.takeIf { it.isActive }?.let { return@withLock it }
            if (!isManual) {
                val now = System.currentTimeMillis()
                if (now - prefs.lastUpdateCheckTime in 0L until AUTO_CHECK_INTERVAL_MS ||
                    now - prefs.lastUpdateAttemptTime in 0L until RETRY_INTERVAL_MS
                ) {
                    return@withContext UpdateCheckResult.UpToDate
                }
            }
            checkScope.async { fetchUpdate(prefs) }.also { inFlight = it }
        }
        // Only automatic checks honor ignored tags, even when the request is shared.
        val result = check.await()
        if (!isManual && result is UpdateCheckResult.Available &&
            result.release.tagName == prefs.ignoredUpdateTag
        ) {
            UpdateCheckResult.UpToDate
        } else {
            result
        }
    }

    private fun fetchUpdate(prefs: AppPreferencesUtils): UpdateCheckResult = runCatching {
        prefs.lastUpdateAttemptTime = System.currentTimeMillis()
        val request = Request.Builder()
            .url(RELEASES_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TiebaLitePlus/${BuildConfig.VERSION_NAME}")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val latest = parseLatestRelease(response.body?.string().orEmpty())
            prefs.lastUpdateCheckTime = System.currentTimeMillis()
            if (latest != null && isNewerVersion(latest.versionName, BuildConfig.VERSION_NAME)) {
                UpdateCheckResult.Available(latest)
            } else {
                UpdateCheckResult.UpToDate
            }
        }
    }.getOrElse { UpdateCheckResult.Error(it) }

    fun openDownload(context: Context, release: AppReleaseInfo) {
        fun open(url: String): Boolean = runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.isSuccess

        if (release.apkDownloadUrl?.let { open(it) } != true && !open(release.htmlUrl)) {
            context.toastShort(R.string.toast_update_browser_unavailable)
        }
    }

    private fun parseLatestRelease(json: String): AppReleaseInfo? {
        val array = JSONArray(json)
        for (i in 0 until minOf(array.length(), 5)) {
            val obj = array.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
            val tagName = obj.optString("tag_name").trim()
            val htmlUrl = obj.optString("html_url").trim()
            if (tagName.isEmpty() || htmlUrl.isEmpty()) continue
            val versionName = tagName.removePrefix("v").removePrefix("V")
            val title = obj.optString("name").trim().ifEmpty { tagName }
            val releaseNotes = obj.optString("body").trim()
            var apkUrl: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name")
                    val downloadUrl = asset.optString("browser_download_url").trim()
                    if (name.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotEmpty()) {
                        apkUrl = downloadUrl
                        break
                    }
                }
            }
            return AppReleaseInfo(
                tagName = tagName,
                versionName = versionName,
                title = title,
                releaseNotes = releaseNotes,
                htmlUrl = htmlUrl,
                apkDownloadUrl = apkUrl,
            )
        }
        return null
    }

    internal fun isNewerVersion(remoteVersion: String, localVersion: String): Boolean {
        val remote = parseVersion(remoteVersion)
        val local = parseVersion(localVersion)
        val maxMain = maxOf(remote.main.size, local.main.size)
        for (i in 0 until maxMain) {
            val r = remote.main.getOrElse(i) { 0 }
            val l = local.main.getOrElse(i) { 0 }
            if (r != l) return r > l
        }
        if (remote.tier != local.tier) return remote.tier > local.tier
        return remote.sub > local.sub
    }

    private data class ParsedVersion(
        val main: List<Int>,
        val tier: Int,
        val sub: Int,
    )

    private fun parseVersion(raw: String): ParsedVersion {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore("+")
        val mainPart = cleaned.substringBefore("-")
        val suffixPart = cleaned.substringAfter("-", "")
        val mainNums = mainPart.split(".").map { it.toIntOrNull() ?: 0 }
        val lower = suffixPart.lowercase()
        val tier = when {
            lower.startsWith("alpha") -> -3
            lower.startsWith("beta") -> -2
            lower.startsWith("rc") -> -1
            lower.isEmpty() -> 0
            lower.startsWith("plus") -> 1
            else -> -4
        }
        val sub = Regex("\\d+").find(lower)?.value?.toIntOrNull() ?: 0
        return ParsedVersion(main = mainNums, tier = tier, sub = sub)
    }
}

@Composable
fun UpdateAvailableDialog(
    dialogState: DialogState,
    release: AppReleaseInfo?,
    showIgnoreButton: Boolean = true,
) {
    val context = LocalContext.current
    val currentVersion = BuildConfig.VERSION_NAME.substringBefore("+")
    AlertDialog(
        dialogState = dialogState,
        title = {
            Text(
                text = stringResource(
                    id = R.string.title_update_available,
                    release?.tagName.orEmpty(),
                )
            )
        },
        content = {
            Column(
                modifier = Modifier
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(
                        id = R.string.message_update_version_summary,
                        currentVersion,
                        release?.versionName.orEmpty(),
                    ),
                    fontSize = 13.sp,
                    color = ExtendedTheme.colors.textSecondary,
                )
                val notes = release?.releaseNotes.orEmpty()
                if (notes.isNotEmpty()) {
                    Text(
                        text = notes,
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = ExtendedTheme.colors.text,
                    )
                }
            }
        },
        buttons = {
            DialogPositiveButton(
                text = stringResource(id = R.string.button_update_download),
                onClick = {
                    release?.let { AppUpdateChecker.openDownload(context, it) }
                },
            )
            DialogNegativeButton(
                text = stringResource(id = R.string.button_update_later),
            )
            if (showIgnoreButton) {
                DialogNegativeButton(
                    text = stringResource(id = R.string.button_update_ignore),
                    onClick = {
                        release?.let { context.appPreferences.ignoredUpdateTag = it.tagName }
                    },
                )
            }
        },
    )
}
