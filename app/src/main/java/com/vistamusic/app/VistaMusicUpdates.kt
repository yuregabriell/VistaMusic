package com.vistamusic.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val REPO = "yuregabriell/VistaMusic"
private const val MAX_APK = 200L * 1024 * 1024
private val releaseTag = Regex("^v(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})$")
private data class VmRelease(val tag: String, val url: String, val size: Long)

@Suppress("DEPRECATION")
internal fun vmInstalledVersion(context: Context): String =
    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"

private fun versionParts(tag: String): List<Int>? =
    releaseTag.matchEntire(tag)?.groupValues?.drop(1)?.map { it.toInt() }

private fun newer(candidate: String, installed: String): Boolean {
    val a = versionParts(candidate) ?: return false
    val b = versionParts("v" + installed.removePrefix("v")) ?: return false
    for (i in a.indices) if (a[i] != b[i]) return a[i] > b[i]
    return false
}

private object VmUpdates {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .followSslRedirects(false).build()

    suspend fun check(context: Context): VmRelease? = withContext(Dispatchers.IO) {
        val installed = vmInstalledVersion(context)
        val request = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases?per_page=20")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "VistaMusic-Android").build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub indisponível (${response.code})")
            val body = response.body ?: throw IOException("Resposta vazia")
            val data = body.source()
            if (data.request(2L * 1024 * 1024 + 1)) throw IOException("Resposta demasiado grande")
            val releases = JSONArray(data.readUtf8())
            val candidates = mutableListOf<VmRelease>()
            for (i in 0 until releases.length()) {
                val release = releases.optJSONObject(i) ?: continue
                val tag = release.optString("tag_name")
                if (release.optBoolean("draft") || !newer(tag, installed)) continue
                val assets = release.optJSONArray("assets") ?: continue
                for (j in 0 until assets.length()) {
                    val asset = assets.optJSONObject(j) ?: continue
                    val name = asset.optString("name")
                    if (name != "VistaMusic-$tag-debug.apk" && name != "VistaMusic-$tag.apk") continue
                    val url = asset.optString("browser_download_url")
                    if (url != "https://github.com/$REPO/releases/download/$tag/$name") continue
                    val size = asset.optLong("size")
                    if (size in 1..MAX_APK) candidates.add(VmRelease(tag, url, size))
                }
            }
            candidates.reduceOrNull { best, next ->
                if (newer(next.tag, best.tag)) next else best
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> =
        if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners.orEmpty().map { it.toCharsString() }.toSet()
        } else info.signatures.orEmpty().map { it.toCharsString() }.toSet()

    @Suppress("DEPRECATION")
    private fun code(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun verify(context: Context, apk: File, release: VmRelease) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val installed = pm.getPackageInfo(context.packageName, flags)
        val downloaded = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw IOException("APK inválido")
        if (downloaded.packageName != context.packageName ||
            code(downloaded) <= code(installed) ||
            "v" + downloaded.versionName != release.tag)
            throw IOException("O APK não corresponde à versão esperada")
        val expected = signers(installed)
        if (expected.isEmpty() || expected != signers(downloaded))
            throw IOException("A assinatura do APK é diferente. A instalação foi bloqueada para proteger os teus dados.")
    }

    suspend fun download(context: Context, release: VmRelease, progress: suspend (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val part = File(dir, "download.part.apk")
            val apk = File(dir, "VistaMusic-${release.tag}.apk")
            part.delete()
            try {
                http.newCall(Request.Builder().url(release.url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("Download indisponível (${response.code})")
                    val body = response.body ?: throw IOException("APK vazio")
                    if (body.contentLength() > MAX_APK) throw IOException("APK demasiado grande")
                    var total = 0L
                    var lastReport = -1
                    body.byteStream().use { input ->
                        part.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                                if (total > release.size || total > MAX_APK) throw IOException("Tamanho do APK inválido")
                                output.write(buffer, 0, n)
                                val percent = (total * 100 / release.size).toInt()
                                if (percent != lastReport) {
                                    lastReport = percent
                                    progress(percent / 100f)
                                }
                            }
                        }
                    }
                    if (total != release.size) throw IOException("Download incompleto")
                }
                verify(context, part, release)
                apk.delete()
                if (!part.renameTo(apk)) throw IOException("Não foi possível guardar o APK")
                dir.listFiles()?.filter { it != apk }?.forEach { it.delete() }
                apk
            } finally { part.delete() }
        }

    fun install(context: Context, apk: File): Boolean {
        if (!context.packageManager.canRequestPackageInstalls()) {
            context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)))
            return false
        }
        val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", apk)
        context.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        return true
    }
}

@Composable
internal fun VmUpdatePrompt(checkRequest: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<VmRelease?>(null) }
    var checking by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var ready by remember { mutableStateOf<File?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(checkRequest) {
        if (progress != null || ready != null) return@LaunchedEffect
        checking = true
        try {
            release = VmUpdates.check(context)
            if (checkRequest > 0 && release == null) message = "Já tens a versão mais recente."
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("VistaMusicUpdate", "Update check failed", e)
            if (checkRequest > 0) message = "Não foi possível verificar atualizações. Tenta novamente."
        } finally { checking = false }
    }

    val available = release
    val file = ready
    when {
        progress != null -> AlertDialog(onDismissRequest = {}, title = { Text("A descarregar atualização") },
            text = { Column {
                LinearProgressIndicator(progress = { progress ?: 0f })
                Text("${((progress ?: 0f) * 100).toInt()}%")
            } }, confirmButton = {})
        file != null -> AlertDialog(onDismissRequest = { ready = null; release = null },
            title = { Text("Atualização pronta") },
            text = { Text("Confirma a instalação no Android. Se solicitado, permite instalar aplicações desta origem e volta aqui.") },
            confirmButton = { TextButton(onClick = {
                try { VmUpdates.install(context, file) }
                catch (e: Exception) { ready = null; release = null; message = "Não foi possível abrir o instalador." }
            }) { Text("Instalar") } },
            dismissButton = { TextButton(onClick = { ready = null; release = null }) { Text("Mais tarde") } })
        available != null -> AlertDialog(onDismissRequest = { release = null },
            title = { Text("Nova versão do VistaMusic") },
            text = { Text("A versão ${available.tag.removePrefix("v")} está disponível. Atualiza sem apagar a biblioteca, desde que a assinatura seja compatível.") },
            confirmButton = { TextButton(onClick = {
                progress = 0f
                scope.launch {
                    try {
                        ready = VmUpdates.download(context, available) { value ->
                            withContext(Dispatchers.Main) { progress = value }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        release = null
                        message = e.message ?: "Não foi possível descarregar a atualização."
                    } finally { progress = null }
                }
            }) { Text("Descarregar") } },
            dismissButton = { TextButton(onClick = { release = null }) { Text("Mais tarde") } })
        message != null -> AlertDialog(onDismissRequest = { message = null },
            title = { Text("Atualizações") }, text = { Text(message.orEmpty()) },
            confirmButton = { TextButton(onClick = { message = null }) { Text("OK") } })
        checking && checkRequest > 0 -> AlertDialog(onDismissRequest = {},
            title = { Text("A verificar atualizações…") }, confirmButton = {})
    }
}
