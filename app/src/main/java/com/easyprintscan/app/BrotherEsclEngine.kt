package com.easyprintscan.app

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object BrotherEsclEngine {

    enum class ScanSource(val esclName: String, val duplex: Boolean) {
        PLATEN("Platen", false),
        FEEDER_SIMPLEX("Feeder", false),
        FEEDER_DUPLEX("Feeder", true)
    }

    data class ScanResult(
        val savedFiles: List<String>,
        val rawLog: String
    )

    suspend fun scanBrother(
        context: Context,
        ip: String,
        source: ScanSource,
        resolution: Int = 300,
        colorMode: String = "RGB24", // أو "BlackAndWhite1" / "Grayscale8"
        useHttpsFallback: Boolean = true
    ): Result<ScanResult> = withContext(Dispatchers.IO) {
        val log = StringBuilder()
        try {
            val baseUrl = resolveBaseUrl(ip, useHttpsFallback, log)
            val scanJobsUrl = "$baseUrl/eSCL/ScanJobs"

            val xmlPayload = """
                <?xml version="1.0" encoding="UTF-8"?>
                <scan:ScanSettings xmlns:pwg="http://www.pwg.org/schemas/2010/12/sm"
                                   xmlns:scan="http://schemas.hp.com/imaging/escl/2011/05/03">
                    <pwg:Version>2.0</pwg:Version>
                    <scan:Intent>Document</scan:Intent>
                    <scan:InputSource>${source.esclName}</scan:InputSource>
                    <scan:Duplex>${source.duplex}</scan:Duplex>
                    <scan:ColorMode>$colorMode</scan:ColorMode>
                    <scan:XResolution>$resolution</scan:XResolution>
                    <scan:YResolution>$resolution</scan:YResolution>
                    <pwg:DocumentFormat>image/jpeg</pwg:DocumentFormat>
                </scan:ScanSettings>
            """.trimIndent()

            val postConn = (URL(scanJobsUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 20000
                setRequestProperty("Content-Type", "text/xml; charset=utf-8")
                setRequestProperty("Accept", "*/*")
            }

            postConn.outputStream.use { it.write(xmlPayload.toByteArray(Charsets.UTF_8)) }

            val postCode = postConn.responseCode
            log.appendLine("POST $scanJobsUrl -> HTTP $postCode")

            if (postCode != HttpURLConnection.HTTP_CREATED && postCode != HttpURLConnection.HTTP_OK) {
                val errText = postConn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                return@withContext Result.failure(
                    Exception("Brother eSCL رفض المهمة (HTTP $postCode): ${errText.take(200)}")
                )
            }

            var jobLocation = postConn.getHeaderField("Location")
                ?: return@withContext Result.failure(Exception("لم يتم إرجاع Location للمهمة"))

            if (jobLocation.startsWith("/")) {
                jobLocation = "$baseUrl$jobLocation"
            }
            log.appendLine("Job: $jobLocation")

            val savedNames = mutableListOf<String>()
            var pageIndex = 0
            var emptyRetries = 0

            while (true) {
                val nextDocUrl = if (jobLocation.endsWith("/")) {
                    "${jobLocation}NextDocument"
                } else {
                    "$jobLocation/NextDocument"
                }

                val getConn = (URL(nextDocUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8000
                    readTimeout = 60000
                }

                val code = getConn.responseCode
                when (code) {
                    HttpURLConnection.HTTP_OK -> {
                        emptyRetries = 0
                        pageIndex++
                        val bytes = getConn.inputStream.readBytes()
                        val fileName = "Brother_L5750DW_${System.currentTimeMillis()}_p$pageIndex.jpg"
                        saveJpegToDownloads(context, fileName, bytes)
                        savedNames.add(fileName)
                        log.appendLine("Saved $fileName (${bytes.size} bytes)")
                    }
                    HttpURLConnection.HTTP_UNAVAILABLE -> { // 503 أثناء تحضير الورقة
                        emptyRetries++
                        if (emptyRetries > 12) break
                        Thread.sleep(1000)
                    }
                    HttpURLConnection.HTTP_NOT_FOUND, HttpURLConnection.HTTP_NO_CONTENT -> {
                        break
                    }
                    else -> {
                        if (savedNames.isEmpty()) {
                            return@withContext Result.failure(Exception("فشل سحب الصفحة: HTTP $code"))
                        }
                        break
                    }
                }
            }

            if (savedNames.isEmpty()) {
                return@withContext Result.failure(Exception("لم يتم استلام أي صفحة من الطابعة"))
            }

            Result.success(ScanResult(savedNames, log.toString()))
        } catch (e: Exception) {
            log.appendLine("Error: ${e.message}")
            Result.failure(Exception("${e.message}\n---\n$log"))
        }
    }

    private fun resolveBaseUrl(ip: String, useHttpsFallback: Boolean, log: StringBuilder): String {
        val cleanIp = ip.removePrefix("http://").removePrefix("https://").trim()
        val httpUrl = "http://$cleanIp"
        if (probeCapabilities("$httpUrl/eSCL/ScannerCapabilities")) {
            log.appendLine("Using HTTP eSCL")
            return httpUrl
        }
        if (useHttpsFallback) {
            val httpsUrl = "https://$cleanIp"
            if (probeCapabilities("$httpsUrl/eSCL/ScannerCapabilities")) {
                log.appendLine("Using HTTPS eSCL")
                return httpsUrl
            }
        }
        log.appendLine("Fallback to HTTP eSCL")
        return httpUrl
    }

    private fun probeCapabilities(url: String): Boolean {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 3000
            }
            val ok = conn.responseCode == HttpURLConnection.HTTP_OK
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private fun saveJpegToDownloads(context: Context, fileName: String, bytes: ByteArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/EasyPrintScan/Brother")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                context.contentResolver.openOutputStream(it)?.use { out -> out.write(bytes) }
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "EasyPrintScan/Brother"
            )
            if (!dir.exists()) dir.mkdirs()
            FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
        }
    }
}
