package com.easyprintscan.app.print

import com.easyprintscan.app.model.ColorMode
import com.easyprintscan.app.model.DuplexMode
import com.easyprintscan.app.model.PrintJobOptions
import com.easyprintscan.app.model.PrintProtocol
import com.easyprintscan.app.model.PrinterProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

object PrintEngine {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val BUFFER_SIZE = 65_536

    /**
     * Sends a PDF file straight to the printer WITHOUT re-encoding or rasterizing.
     */
    suspend fun sendPdf(
        printer: PrinterProfile,
        pdfFile: File,
        options: PrintJobOptions,
        onStatus: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!pdfFile.exists() || pdfFile.length() == 0L) {
                throw IllegalArgumentException("ملف الطباعة فارغ أو غير موجود")
            }
            when (options.protocol) {
                PrintProtocol.RAW_9100 -> sendRaw9100(printer.ip, pdfFile, options, usePjl = false, onStatus)
                PrintProtocol.RAW_9100_PJL -> sendRaw9100(printer.ip, pdfFile, options, usePjl = true, onStatus)
                PrintProtocol.IPP_631 -> sendIpp631(printer.ip, pdfFile, options, onStatus)
            }
        }
    }

    private fun sendRaw9100(
        ip: String,
        pdfFile: File,
        options: PrintJobOptions,
        usePjl: Boolean,
        onStatus: (String) -> Unit
    ) {
        val copies = options.copies.coerceIn(1, 999)
        onStatus("جاري الاتصال بالطابعة $ip:9100 ...")

        Socket().use { socket ->
            socket.connect(InetSocketAddress(ip, 9100), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE).use { out ->
                if (usePjl) {
                    val header = buildPjlHeader(options, pdfFile.name)
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    streamFile(pdfFile, out)
                    out.write("\u001B%-12345X@PJL EOJ\r\n\u001B%-12345X".toByteArray(Charsets.US_ASCII))
                } else {
                    // For no-PJL printers, send exact raw PDF stream once per copy
                    repeat(copies) { index ->
                        if (copies > 1) onStatus("إرسال نسخة ${index + 1} من $copies...")
                        streamFile(pdfFile, out)
                    }
                }
                out.flush()
            }
        }
        onStatus("تم إرسال الملف بنجاح إلى $ip (بجودة أصلية 100%).")
    }

    private fun buildPjlHeader(options: PrintJobOptions, jobName: String): String {
        val safeName = jobName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(40)
        val sb = StringBuilder()
        sb.append("\u001B%-12345X@PJL\r\n")
        sb.append("@PJL JOB NAME=\"$safeName\"\r\n")
        sb.append("@PJL SET COPIES=${options.copies.coerceIn(1, 999)}\r\n")
        sb.append("@PJL SET PAPER=${options.paperSize.pjlName}\r\n")
        when (options.duplexMode) {
            DuplexMode.SINGLE -> sb.append("@PJL SET DUPLEX=OFF\r\n")
            DuplexMode.DUPLEX_LONG -> {
                sb.append("@PJL SET DUPLEX=ON\r\n")
                sb.append("@PJL SET BINDING=LONGEDGE\r\n")
            }
            DuplexMode.DUPLEX_SHORT -> {
                sb.append("@PJL SET DUPLEX=ON\r\n")
                sb.append("@PJL SET BINDING=SHORTEDGE\r\n")
            }
        }
        when (options.colorMode) {
            ColorMode.COLOR -> sb.append("@PJL SET RENDERMODE=COLOR\r\n")
            ColorMode.MONO -> sb.append("@PJL SET RENDERMODE=GRAYSCALE\r\n")
            ColorMode.AUTO -> Unit
        }
        sb.append("@PJL ENTER LANGUAGE=PDF\r\n")
        return sb.toString()
    }

    private suspend fun sendIpp631(
        ip: String,
        pdfFile: File,
        options: PrintJobOptions,
        onStatus: (String) -> Unit
    ) {
        val paths = listOf("/ipp/print", "/ipp", "/")
        var lastError: Exception? = null

        for (path in paths) {
            val url = URL("http://$ip:631$path")
            var attempt = 0
            while (attempt < 2) {
                attempt++
                try {
                    onStatus("جاري الإرسال عبر IPP إلى $ip:631$path ...")
                    val ippHeader = buildIppPrintJobHeader("ipp://$ip:631$path", pdfFile.name, options)
                    val totalLen = ippHeader.size.toLong() + pdfFile.length()

                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        doOutput = true
                        setRequestProperty("Content-Type", "application/ipp")
                        setFixedLengthStreamingMode(totalLen)
                    }

                    conn.outputStream.use { out ->
                        out.write(ippHeader)
                        streamFile(pdfFile, out)
                        out.flush()
                    }

                    val code = conn.responseCode
                    val respBytes = runCatching {
                        (if (code in 200..299) conn.inputStream else conn.errorStream)?.readBytes()
                    }.getOrNull() ?: ByteArray(0)
                    conn.disconnect()

                    if (code !in 200..299) {
                        throw IllegalStateException("رفضت الطابعة طلب IPP (HTTP $code)")
                    }
                    if (respBytes.size >= 4) {
                        val statusCode = ((respBytes[2].toInt() and 0xFF) shl 8) or (respBytes[3].toInt() and 0xFF)
                        // 0x0507 = server-error-busy -> retry once after brief delay
                        if (statusCode == 0x0507 && attempt == 1) {
                            onStatus("الطابعة مشغولة مؤقتاً (0x0507)، جاري إعادة المحاولة...")
                            delay(1500)
                            continue
                        }
                        if (statusCode >= 0x0400) {
                            throw IllegalStateException(
                                "خطأ IPP من الطابعة: 0x${statusCode.toString(16).uppercase()}"
                            )
                        }
                    }

                    onStatus("تم الإرسال عبر IPP بنجاح إلى $ip (بجودة أصلية 100%).")
                    return
                } catch (e: Exception) {
                    lastError = e
                    break
                }
            }
        }
        throw lastError ?: IllegalStateException("فشل الاتصال عبر IPP 631 على $ip")
    }

    private fun buildIppPrintJobHeader(printerUri: String, jobName: String, options: PrintJobOptions): ByteArray {
        val baos = ByteArrayOutputStream()
        val dos = DataOutputStream(baos)

        // IPP 1.1, Print-Job (0x0002), Request ID = 1
        dos.writeByte(0x01)
        dos.writeByte(0x01)
        dos.writeShort(0x0002)
        dos.writeInt(1)

        // Operation attributes group
        dos.writeByte(0x01)
        writeIppAttr(dos, 0x47, "attributes-charset", "utf-8".toByteArray(Charsets.UTF_8))
        writeIppAttr(dos, 0x48, "attributes-natural-language", "en".toByteArray(Charsets.UTF_8))
        writeIppAttr(dos, 0x45, "printer-uri", printerUri.toByteArray(Charsets.UTF_8))
        writeIppAttr(dos, 0x42, "requesting-user-name", "EasyPrintScan".toByteArray(Charsets.UTF_8))
        writeIppAttr(dos, 0x42, "job-name", jobName.take(64).toByteArray(Charsets.UTF_8))
        writeIppAttr(dos, 0x49, "document-format", "application/pdf".toByteArray(Charsets.UTF_8))

        // Job attributes group
        dos.writeByte(0x02)
        val copiesBytes = byteArrayOf(
            ((options.copies shr 24) and 0xFF).toByte(),
            ((options.copies shr 16) and 0xFF).toByte(),
            ((options.copies shr 8) and 0xFF).toByte(),
            (options.copies and 0xFF).toByte()
        )
        writeIppAttr(dos, 0x21, "copies", copiesBytes)
        writeIppAttr(dos, 0x44, "media", options.paperSize.ippName.toByteArray(Charsets.UTF_8))

        val sides = when (options.duplexMode) {
            DuplexMode.SINGLE -> "one-sided"
            DuplexMode.DUPLEX_LONG -> "two-sided-long-edge"
            DuplexMode.DUPLEX_SHORT -> "two-sided-short-edge"
        }
        writeIppAttr(dos, 0x44, "sides", sides.toByteArray(Charsets.UTF_8))

        val color = when (options.colorMode) {
            ColorMode.AUTO -> "auto"
            ColorMode.COLOR -> "color"
            ColorMode.MONO -> "monochrome"
        }
        writeIppAttr(dos, 0x44, "print-color-mode", color.toByteArray(Charsets.UTF_8))

        // End of attributes
        dos.writeByte(0x03)
        dos.flush()
        return baos.toByteArray()
    }

    private fun writeIppAttr(dos: DataOutputStream, tag: Int, name: String, value: ByteArray) {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        dos.writeByte(tag)
        dos.writeShort(nameBytes.size)
        dos.write(nameBytes)
        dos.writeShort(value.size)
        dos.write(value)
    }

    private fun streamFile(file: File, out: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
        }
    }
}
