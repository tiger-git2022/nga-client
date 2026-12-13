package sp.phone.common

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import gov.anzong.androidnga.base.util.ToastUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Fork（tiger-git2022）：在应用里下载新版本的 APK 并调起系统安装，不用跳到浏览器。
 *
 * APK 下到 cacheDir/update/（同一个版本下完后再点直接安装），通过 FileProvider 交给系统安装器；
 * 第一次安装前系统会要求在设置里允许「安装未知应用」（权限 REQUEST_INSTALL_PACKAGES 只在 custom 构建的清单里声明）。
 */
object ForkUpdateDownloader {

    private const val PROXY_GITHUB_PREFIX = "https://gh.19890704.xyz/github/"
    private const val PROXY_MIN_SPEED_BYTES_PER_SEC = 200L * 1024
    private const val PROXY_SLOW_WARMUP_SECONDS = 8
    private const val SPEED_WINDOW_SECONDS = 5
    private const val DIRECT_PROBE_TIMEOUT_MS = 10_000
    private const val NORMAL_CONNECT_TIMEOUT_MS = 15_000
    private const val NORMAL_READ_TIMEOUT_MS = 30_000

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var running: Task? = null

    private class Task {
        @Volatile
        var cancelled = false

        @Volatile
        var activeConn: HttpURLConnection? = null

        fun cancel() {
            cancelled = true
            runCatching { activeConn?.disconnect() }
        }
    }

    private class ProxySlowException(speed: Long) : IOException("Proxy download too slow ($speed B/s)")

    internal fun toDirectGithubUrl(url: String): String? =
        if (url.startsWith(PROXY_GITHUB_PREFIX)) {
            "https://github.com/" + url.removePrefix(PROXY_GITHUB_PREFIX)
        } else {
            null
        }

    internal fun shouldAbortSlowProxy(seconds: Int, speedBytesPerSec: Long): Boolean =
        seconds >= PROXY_SLOW_WARMUP_SECONDS && speedBytesPerSec < PROXY_MIN_SPEED_BYTES_PER_SEC

    @JvmStatic
    fun download(activity: Activity, url: String, tag: String) {
        if (running != null) {
            ToastUtils.info("正在下载更新…")
            return
        }
        val dir = File(activity.cacheDir, "update")
        val name = "nga-custom-" + tag.replace(Regex("[^0-9A-Za-z._-]"), "_") + ".apk"
        val target = File(dir, name)
        if (target.isFile && target.length() > 0) {
            install(activity, target)
            return
        }
        // 旧版本的安装包和没下完的文件都删掉
        dir.listFiles()?.forEach { it.delete() }
        dir.mkdirs()
        val part = File(dir, "$name.part")

        val density = activity.resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            max = 1000
        }
        val text = TextView(activity).apply { text = "正在连接…" }
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(progress)
            addView(text)
        }
        val task = Task()
        running = task
        val dialog = AlertDialog.Builder(activity)
            .setTitle("下载 $tag")
            .setView(layout)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> task.cancel() }
            .show()

        thread(name = "fork-update-download") {
            val result = runCatching {
                downloadWithFallback(url, part, task) { done, total -> post(progress, text, done, total) }
            }
            mainHandler.post {
                running = null
                if (dialog.isShowing && !activity.isDestroyed) runCatching { dialog.dismiss() }
                val error = result.exceptionOrNull()
                when {
                    task.cancelled || error is CancellationException -> part.delete()
                    error != null -> {
                        part.delete()
                        ToastUtils.error("下载失败：${error.message ?: error.javaClass.simpleName}")
                    }
                    !part.renameTo(target) -> ToastUtils.error("下载失败：无法保存安装包")
                    activity.isFinishing || activity.isDestroyed -> ToastUtils.success("新版本已下载，再次检查更新即可安装")
                    else -> install(activity, target)
                }
            }
        }
    }

    private fun downloadWithFallback(
        url: String,
        part: File,
        task: Task,
        onProgress: (Long, Long) -> Unit,
    ) {
        val directUrl = toDirectGithubUrl(url)
        if (directUrl == null) {
            fetchWithResume(url, part, task, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
            return
        }
        try {
            fetchWithResume(url, part, task, abortIfSlowProxy = true, directProbe = false, onProgress = onProgress)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ProxySlowException) {
            if (task.cancelled) return
            // Keep already-downloaded bytes and resume from GitHub directly; if GitHub is unreachable (no VPN),
            // return to the proxy without the slow-proxy speed floor so the download still finishes.
            try {
                fetchWithResume(directUrl, part, task, abortIfSlowProxy = false, directProbe = true, onProgress = onProgress)
            } catch (directError: CancellationException) {
                throw directError
            } catch (_: Exception) {
                if (task.cancelled) return
                fetchWithResume(url, part, task, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
            }
        } catch (e: Exception) {
            if (task.cancelled) throw e
            part.delete()
            fetchWithResume(directUrl, part, task, abortIfSlowProxy = false, directProbe = false, onProgress = onProgress)
        }
    }

    private fun fetchWithResume(
        url: String,
        out: File,
        task: Task,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
        onProgress: (Long, Long) -> Unit,
    ) {
        var retriedAfterRangeError = false
        while (true) {
            if (task.cancelled) return
            val saved = if (out.isFile) out.length() else 0L
            val retryFromStart = fetchOnce(
                url = url,
                out = out,
                saved = saved,
                task = task,
                abortIfSlowProxy = abortIfSlowProxy,
                directProbe = directProbe,
                onProgress = onProgress,
            )
            if (!retryFromStart) return
            if (retriedAfterRangeError) throw IOException("HTTP 416")
            retriedAfterRangeError = true
            out.delete()
        }
    }

    private var lastPost = 0L

    private fun post(progress: ProgressBar, text: TextView, done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastPost < 100 && done != total) return
        lastPost = now
        mainHandler.post {
            if (total > 0) {
                progress.isIndeterminate = false
                progress.progress = (done * 1000 / total).toInt().coerceIn(0, 1000)
                text.text = String.format(Locale.US, "%.1f / %.1f MB", done / 1048576f, total / 1048576f)
            } else {
                text.text = String.format(Locale.US, "%.1f MB", done / 1048576f)
            }
        }
    }

    private fun fetchOnce(
        url: String,
        out: File,
        saved: Long,
        task: Task,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
        onProgress: (Long, Long) -> Unit,
    ): Boolean {
        val bytesThisAttempt = AtomicLong(0L)
        val abortedForSlowProxy = AtomicBoolean(false)
        val slowAbortSpeed = AtomicLong(0L)
        val finished = AtomicBoolean(false)
        val activeConnRef = AtomicReference<HttpURLConnection?>(null)

        val watchdog = if (abortIfSlowProxy) {
            thread(name = "fork-update-speed-watchdog", isDaemon = true) {
                val samples = ArrayDeque<Long>()
                var seconds = 0
                while (!finished.get() && !task.cancelled) {
                    try {
                        Thread.sleep(1_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (finished.get() || task.cancelled) break
                    seconds++
                    samples.addLast(bytesThisAttempt.get())
                    if (samples.size > SPEED_WINDOW_SECONDS + 1) samples.removeFirst()
                    if (samples.size <= SPEED_WINDOW_SECONDS) continue
                    val speed = (samples.last() - samples.first()) / SPEED_WINDOW_SECONDS
                    if (shouldAbortSlowProxy(seconds, speed)) {
                        slowAbortSpeed.set(speed)
                        abortedForSlowProxy.set(true)
                        runCatching { activeConnRef.get()?.disconnect() }
                        break
                    }
                }
            }
        } else {
            null
        }

        val connectTimeout = if (directProbe) DIRECT_PROBE_TIMEOUT_MS else NORMAL_CONNECT_TIMEOUT_MS
        val readTimeout = if (directProbe) DIRECT_PROBE_TIMEOUT_MS else NORMAL_READ_TIMEOUT_MS

        try {
            var currentUrl = URL(url)
            var conn = currentUrl.openConnection() as HttpURLConnection
            activeConnRef.set(conn)
            task.activeConn = conn
            // GitHub 的下载地址会重定向到另一个域名，自己跟随，最多 5 次
            var redirects = 0
            val code: Int
            while (true) {
                if (task.cancelled) return false
                conn.connectTimeout = connectTimeout
                conn.readTimeout = readTimeout
                conn.instanceFollowRedirects = true
                if (saved > 0) conn.setRequestProperty("Range", "bytes=$saved-")
                val status = conn.responseCode
                if (status in 300..399 && redirects < 5) {
                    val location = conn.getHeaderField("Location") ?: throw IOException("HTTP $status")
                    conn.disconnect()
                    currentUrl = URL(currentUrl, location)
                    conn = currentUrl.openConnection() as HttpURLConnection
                    activeConnRef.set(conn)
                    task.activeConn = conn
                    redirects++
                    continue
                }
                code = status
                break
            }

            if (code == 416 && saved > 0) return true
            val append = saved > 0 && code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !append) throw IOException("HTTP $code")

            val startOffset = if (append) saved else 0L
            val bodyLength = conn.contentLengthLong
            val total = if (bodyLength > 0) startOffset + bodyLength else -1L
            conn.inputStream.use { input ->
                FileOutputStream(out, append).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (task.cancelled) return false
                        if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        val received = bytesThisAttempt.addAndGet(n.toLong())
                        onProgress(startOffset + received, total)
                    }
                }
            }
            if (bodyLength > 0 && bytesThisAttempt.get() != bodyLength) {
                if (task.cancelled) return false
                if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                throw IOException("下载不完整")
            }
            return false
        } catch (e: IOException) {
            if (task.cancelled) return false
            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
            throw e
        } finally {
            finished.set(true)
            watchdog?.interrupt()
            val conn = activeConnRef.get()
            if (task.activeConn === conn) task.activeConn = null
            runCatching { conn?.disconnect() }
        }
    }

    private fun install(activity: Activity, apk: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(activity)
                .setTitle("需要允许安装应用")
                .setMessage("新版本已下载。请在接下来的设置里允许本应用「安装未知应用」，返回后再点一次检查更新即可安装。")
                .setPositiveButton("去设置") { _, _ ->
                    runCatching {
                        activity.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + activity.packageName))
                        )
                    }
                }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val uri = FileProvider.getUriForFile(activity, activity.packageName, apk)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(intent) }.onFailure { ToastUtils.error("无法打开安装程序") }
    }
}
