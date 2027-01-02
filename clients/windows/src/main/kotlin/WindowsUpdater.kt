package dev.runmeet

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

internal object WindowsUpdater {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun isInstalledApp(): Boolean = !System.getProperty("jpackage.app-path").isNullOrBlank()

    private data class ReleaseAssets(val zipUrl: String, val zipName: String, val sumsUrl: String?)

    private fun resolveAssets(version: String): ReleaseAssets {
        val clean = version.removePrefix("v")
        val tag = "v$clean"
        val fallbackName = "runmeet-$clean-windows-x64.zip"
        val fallbackUrl = "https://github.com/$GITHUB_REPO/releases/download/$tag/$fallbackName"
        val fallbackSums = "https://github.com/$GITHUB_REPO/releases/download/$tag/SHA256SUMS"

        val req = Request.Builder()
            .url("https://api.github.com/repos/$GITHUB_REPO/releases/tags/$tag")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "RunMeet/$APP_VERSION")
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ReleaseAssets(fallbackUrl, fallbackName, fallbackSums)
                val body = JSONObject(resp.body?.string().orEmpty())
                val assets = body.optJSONArray("assets") ?: return@use ReleaseAssets(fallbackUrl, fallbackName, fallbackSums)
                var zipUrl: String? = null
                var zipName: String? = null
                var sumsUrl: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name")
                    val dl = a.optString("browser_download_url")
                    if (name.endsWith("-windows-x64.zip", ignoreCase = true) && dl.isNotBlank()) {
                        zipUrl = dl; zipName = name
                    } else if (name.equals("SHA256SUMS", ignoreCase = true) && dl.isNotBlank()) {
                        sumsUrl = dl
                    }
                }
                ReleaseAssets(zipUrl ?: fallbackUrl, zipName ?: fallbackName, sumsUrl)
            }
        }.getOrDefault(ReleaseAssets(fallbackUrl, fallbackName, fallbackSums))
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun fetchExpectedSha256(sumsUrl: String?, fileName: String): String? {
        if (sumsUrl.isNullOrBlank()) return null
        return runCatching {
            val req = Request.Builder().url(sumsUrl).header("User-Agent", "RunMeet/$APP_VERSION").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string().orEmpty().lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.endsWith(fileName) }
                    ?.split(Regex("\\s+"))
                    ?.firstOrNull()
                    ?.takeIf { it.length == 64 }
            }
        }.getOrNull()
    }

    private fun unzipSafe(zipFile: File, destDir: File) {
        val destCanonical = destDir.canonicalPath + File.separator
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val outFile = File(destDir, entry.name)
                val outCanonical = outFile.canonicalPath
                require(outCanonical.startsWith(destCanonical)) { "检测到非法压缩包路径" }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
            }
        }
    }

    /**
     * Downloads, verifies (SHA-256), extracts, and schedules an atomic replacement + relaunch
     * for the packaged Windows RunMeet app. Throws on failure so caller can surface an error.
     */
    fun downloadAndApply(
        info: UpdateInfo,
        onProgress: (progress: Float?, stage: String) -> Unit
    ) {
        val exeProp = System.getProperty("jpackage.app-path")
            ?: error("当前为开发运行模式，请通过浏览器前往 GitHub Release 下载安装包")
        val exeFile = Path.of(exeProp).toAbsolutePath().normalize().toFile()
        val installDir = exeFile.parentFile ?: error("无法定位安装目录")
        require(exeFile.exists() && installDir.isDirectory) { "未找到当前可执行文件：$exeFile" }

        // Check write permission before spending bandwidth downloading
        val probe = File(installDir, ".runmeet-update-write-check")
        runCatching {
            probe.writeText("ok")
            probe.delete()
        }.onFailure {
            error("安装目录无写入权限（${installDir.path}），请以管理员身份运行或手动下载覆盖")
        }

        val cleanVer = info.latestVersion.removePrefix("v")
        onProgress(0f, "正在获取 v$cleanVer 安装包信息…")
        val assets = resolveAssets(cleanVer)

        val workDir = Files.createTempDirectory("runmeet-update-$cleanVer-").toFile()
        val zipFile = File(workDir, assets.zipName)
        val extractDir = File(workDir, "extracted").apply { mkdirs() }

        val req = Request.Builder().url(assets.zipUrl).header("User-Agent", "RunMeet/$APP_VERSION").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("下载失败（HTTP ${resp.code}），请稍后重试或手动下载")
            val body = resp.body ?: error("安装包响应为空")
            val total = body.contentLength()
            body.byteStream().use { input ->
                FileOutputStream(zipFile).use { output ->
                    val buf = ByteArray(65536)
                    var readTotal = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        val now = System.nanoTime()
                        if (now - lastReport >= 120_000_000L) {
                            lastReport = now
                            val mb = readTotal / (1024.0 * 1024.0)
                            if (total > 0L) {
                                val totalMb = total / (1024.0 * 1024.0)
                                val pct = (readTotal.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                                onProgress(pct, "正在下载 v$cleanVer（%.1f / %.1f MB）…".format(mb, totalMb))
                            } else {
                                onProgress(null, "正在下载 v$cleanVer（已下载 %.1f MB）…".format(mb))
                            }
                        }
                    }
                }
            }
        }

        onProgress(1f, "正在校验 SHA-256 完整性…")
        val expectedHash = fetchExpectedSha256(assets.sumsUrl, assets.zipName)
        if (expectedHash != null) {
            val actualHash = sha256File(zipFile)
            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                runCatching { workDir.deleteRecursively() }
                error("安装包 SHA-256 校验失败，已取消更新")
            }
        }

        onProgress(null, "正在解压更新文件…")
        unzipSafe(zipFile, extractDir)

        val newRoot = File(extractDir, "RunMeet").takeIf { File(it, "RunMeet.exe").isFile }
            ?: extractDir.takeIf { File(it, "RunMeet.exe").isFile }
            ?: error("安装包中未找到 RunMeet.exe")

        onProgress(null, "正在准备重启并完成更新…")
        val pid = ProcessHandle.current().pid()
        val script = File(workDir, "apply-update.ps1")
        fun psQuote(s: String) = "'" + s.replace("'", "''") + "'"
        script.writeText(
            """
            |${'$'}ErrorActionPreference = 'SilentlyContinue'
            |${'$'}targetPid = $pid
            |for (${'$'}i = 0; ${'$'}i -lt 40; ${'$'}i++) {
            |    if (-not (Get-Process -Id ${'$'}targetPid -ErrorAction SilentlyContinue)) { break }
            |    Start-Sleep -Milliseconds 500
            |}
            |Start-Sleep -Milliseconds 400
            |${'$'}src = ${psQuote(newRoot.absolutePath)}
            |${'$'}dst = ${psQuote(installDir.absolutePath)}
            |& robocopy ${'$'}src ${'$'}dst /MIR /R:6 /W:1 /NFL /NDL /NJH /NJS /NP | Out-Null
            |if (${'$'}LASTEXITCODE -ge 8) {
            |    Copy-Item -Path (Join-Path ${'$'}src '*') -Destination ${'$'}dst -Recurse -Force
            |}
            |Start-Process -FilePath ${psQuote(exeFile.absolutePath)}
            |Start-Sleep -Seconds 2
            |Remove-Item -Path ${psQuote(workDir.absolutePath)} -Recurse -Force
            """.trimMargin(),
            Charsets.UTF_8
        )

        ProcessBuilder(
            "powershell.exe",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-WindowStyle",
            "Hidden",
            "-File",
            script.absolutePath
        ).start()
    }
}
