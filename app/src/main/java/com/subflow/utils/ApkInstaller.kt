package com.subflow.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

// downloads the release apk and hands it to the system installer. android installs it over the
// current app (same signing key), so user data is kept, no uninstall needed.
object ApkInstaller {

    private const val MAX_APK_BYTES = 300L * 1024 * 1024

    suspend fun downloadAndInstall(context: Context, url: String): Boolean = withContext(Dispatchers.IO) {
        installFrom(context, url)
    }

    private suspend fun installFrom(context: Context, url: String): Boolean {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val apk = File(dir, "update.apk")
        try {
            val req = Request.Builder().url(url).header("User-Agent", Net.USER_AGENT).build()
            val saved = Net.execute(req, callTimeoutSec = 0) { resp ->
                val body = resp.body?.takeIf { resp.isSuccessful } ?: return@execute false
                if (body.contentLength() > MAX_APK_BYTES) return@execute false
                // stream to disk so a 100MB+ apk never sits in memory
                body.byteStream().use { input ->
                    apk.outputStream().use { out ->
                        val buf = ByteArray(256 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_APK_BYTES) return@execute false
                            out.write(buf, 0, n)
                        }
                    }
                }
                true
            }
            if (!saved || !isTrustedUpdate(context, apk)) {
                apk.delete()
                return false
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return true
        } catch (e: CancellationException) {
            apk.delete()
            throw e
        } catch (e: Exception) {
            apk.delete()
            return false
        }
    }

    private fun isTrustedUpdate(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
        if (candidate.packageName != context.packageName) return false
        val installed = pm.getPackageInfo(context.packageName, flags)
        if (candidate.longVersionCode <= installed.longVersionCode) return false
        val expected = installed.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
        val actual = candidate.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
        return expected.isNotEmpty() && expected == actual
    }
}
