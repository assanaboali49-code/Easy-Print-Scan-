package com.easyprintscan.app.ftp

import com.easyprintscan.app.model.FtpConfig
import com.easyprintscan.app.util.NetworkUtils
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class EmbeddedFtpServer(
    private val rootDir: File,
    private val config: FtpConfig,
    private val onLog: (String) -> Unit,
    private val onFileReceived: (File) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) return
        if (!rootDir.exists()) rootDir.mkdirs()

        executor.execute {
            try {
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", config.port))
                }
                val ip = NetworkUtils.getLocalIpv4Address()
                onLog("خادم FTP يعمل الآن على $ip:${config.port}")

                while (running.get()) {
                    val client = try {
                        serverSocket?.accept() ?: break
                    } catch (_: Exception) {
                        break
                    }
                    executor.execute { handleClient(client) }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onLog("خطأ في تشغيل خادم FTP: ${e.message}")
                }
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        onLog("تم إيقاف خادم FTP.")
    }

    private fun handleClient(control: Socket) {
        val remoteIp = control.inetAddress?.hostAddress ?: "client"
        var passiveSocket: ServerSocket? = null
        var activeAddr: InetSocketAddress? = null
        var authenticated = config.anonymous
        var pendingUser = ""
        var renameFrom: File? = null
        var currentVirtualPath = "/"

        fun send(writer: PrintWriter, line: String) {
            writer.print("$line\r\n")
            writer.flush()
        }

        fun closePassive() {
            runCatching { passiveSocket?.close() }
            passiveSocket = null
        }

        fun openDataSocket(): Socket? {
            return try {
                val ps = passiveSocket
                if (ps != null && !ps.isClosed) {
                    ps.soTimeout = 30_000
                    val s = ps.accept()
                    closePassive()
                    s
                } else {
                    val target = activeAddr ?: return null
                    Socket().apply {
                        connect(target, 15_000)
                        soTimeout = 60_000
                    }
                }
            } catch (_: Exception) {
                closePassive()
                null
            }
        }

        try {
            control.soTimeout = 120_000
            val reader = BufferedReader(InputStreamReader(control.getInputStream(), Charsets.UTF_8))
            val writer = PrintWriter(OutputStreamWriter(control.getOutputStream(), Charsets.UTF_8), true)

            send(writer, "220 EasyPrintScan FTP Server Ready")

            while (running.get()) {
                val rawLine = reader.readLine() ?: break
                if (rawLine.isBlank()) continue

                val spaceIdx = rawLine.indexOf(' ')
                val cmd = (if (spaceIdx > 0) rawLine.substring(0, spaceIdx) else rawLine).uppercase(Locale.US)
                val arg = if (spaceIdx > 0) rawLine.substring(spaceIdx + 1).trim() else ""

                when (cmd) {
                    "USER" -> {
                        pendingUser = arg
                        if (config.anonymous) {
                            authenticated = true
                            send(writer, "230 User logged in (anonymous)")
                        } else {
                            send(writer, "331 Password required for $pendingUser")
                        }
                    }

                    "PASS" -> {
                        if (config.anonymous || (pendingUser == config.username && arg == config.password)) {
                            authenticated = true
                            send(writer, "230 User logged in")
                        } else {
                            authenticated = false
                            send(writer, "530 Login incorrect")
                        }
                    }

                    "SYST" -> send(writer, "215 UNIX Type: L8")

                    "FEAT" -> {
                        send(writer, "211-Features:")
                        send(writer, " UTF8")
                        send(writer, " SIZE")
                        send(writer, " MDTM")
                        send(writer, " PASV")
                        send(writer, " EPSV")
                        send(writer, " MLSD")
                        send(writer, "211 End")
                    }

                    "OPTS" -> send(writer, "200 OK")

                    "TYPE", "MODE", "STRU", "NOOP" -> send(writer, "200 OK")

                    "PWD", "XPWD" -> send(writer, "257 \"$currentVirtualPath\" is current directory")

                    "CWD", "XCWD" -> {
                        currentVirtualPath = if (arg.startsWith("/")) arg else "/$arg"
                        if (!currentVirtualPath.startsWith("/")) currentVirtualPath = "/$currentVirtualPath"
                        send(writer, "250 Directory changed to $currentVirtualPath")
                    }

                    "CDUP", "XCUP" -> {
                        currentVirtualPath = "/"
                        send(writer, "250 Directory changed to /")
                    }

                    "MKD", "XMKD" -> {
                        send(writer, "257 \"${if (arg.startsWith("/")) arg else "/$arg"}\" created")
                    }

                    "RMD", "XRMD" -> send(writer, "250 Directory removed")

                    "PASV" -> {
                        closePassive()
                        activeAddr = null
                        val ps = ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))
                        passiveSocket = ps
                        val port = ps.localPort
                        val localIp = control.localAddress?.hostAddress
                            ?.takeIf { !it.startsWith("127.") && it != "0.0.0.0" && !it.contains(":") }
                            ?: NetworkUtils.getLocalIpv4Address()
                        val parts = localIp.split(".")
                        val p1 = port / 256
                        val p2 = port % 256
                        if (parts.size == 4) {
                            send(writer, "227 Entering Passive Mode (${parts[0]},${parts[1]},${parts[2]},${parts[3]},$p1,$p2).")
                        } else {
                            send(writer, "227 Entering Passive Mode (127,0,0,1,$p1,$p2).")
                        }
                    }

                    "EPSV" -> {
                        closePassive()
                        activeAddr = null
                        val ps = ServerSocket(0, 1, InetAddress.getByName("0.0.0.0"))
                        passiveSocket = ps
                        send(writer, "229 Entering Extended Passive Mode (|||${ps.localPort}|)")
                    }

                    "PORT" -> {
                        closePassive()
                        val p = arg.split(",")
                        if (p.size == 6) {
                            val host = "${p[0]}.${p[1]}.${p[2]}.${p[3]}"
                            val port = (p[4].toIntOrNull() ?: 0) * 256 + (p[5].toIntOrNull() ?: 0)
                            activeAddr = InetSocketAddress(host, port)
                            send(writer, "200 PORT command successful")
                        } else {
                            send(writer, "501 Syntax error in parameters")
                        }
                    }

                    "STOR", "STOU", "APPE" -> {
                        if (!authenticated) {
                            send(writer, "530 Not logged in")
                            continue
                        }
                        val requestedName = extractSafeFileName(arg, cmd == "STOU")
                        val targetFile = resolveUniqueFile(requestedName)

                        send(writer, "150 Opening binary mode data connection for ${targetFile.name}")
                        val dataSocket = openDataSocket()
                        if (dataSocket == null) {
                            send(writer, "425 Can't open data connection")
                            continue
                        }

                        try {
                            var totalBytes = 0L
                            val buf = ByteArray(65_536)
                            BufferedInputStream(dataSocket.getInputStream(), 65_536).use { input ->
                                FileOutputStream(targetFile, cmd == "APPE").use { fos ->
                                    while (true) {
                                        val read = input.read(buf)
                                        if (read <= 0) break
                                        fos.write(buf, 0, read)
                                        totalBytes += read
                                    }
                                    fos.flush()
                                }
                            }
                            dataSocket.close()

                            if (totalBytes > 0L) {
                                send(writer, "226 Transfer complete")
                                onLog("تم استقبال ملف من $remoteIp: ${targetFile.name} (${NetworkUtils.formatFileSize(totalBytes)})")
                                onFileReceived(targetFile)
                            } else {
                                targetFile.delete()
                                send(writer, "226 Transfer complete (0 bytes)")
                            }
                        } catch (e: Exception) {
                            runCatching { dataSocket.close() }
                            if (targetFile.length() == 0L) targetFile.delete()
                            send(writer, "451 Local error in processing")
                            onLog("تعذر استكمال استقبال ملف من $remoteIp: ${e.message}")
                        }
                    }

                    "LIST", "NLST", "MLSD" -> {
                        if (!authenticated) {
                            send(writer, "530 Not logged in")
                            continue
                        }
                        send(writer, "150 Here comes the directory listing")
                        val dataSocket = openDataSocket()
                        if (dataSocket == null) {
                            send(writer, "425 Can't open data connection")
                            continue
                        }
                        try {
                            val listWriter = PrintWriter(OutputStreamWriter(dataSocket.getOutputStream(), Charsets.UTF_8), true)
                            val files = rootDir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
                            val df = SimpleDateFormat("MMM dd HH:mm", Locale.US)
                            val mlDf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                            files.forEach { f ->
                                when (cmd) {
                                    "NLST" -> listWriter.print("${f.name}\r\n")
                                    "MLSD" -> listWriter.print("type=file;size=${f.length()};modify=${mlDf.format(Date(f.lastModified()))}; ${f.name}\r\n")
                                    else -> listWriter.print("-rw-r--r-- 1 owner group ${f.length()} ${df.format(Date(f.lastModified()))} ${f.name}\r\n")
                                }
                            }
                            listWriter.flush()
                            dataSocket.close()
                            send(writer, "226 Directory send OK")
                        } catch (_: Exception) {
                            runCatching { dataSocket.close() }
                            send(writer, "451 Listing failed")
                        }
                    }

                    "SIZE" -> {
                        val f = File(rootDir, extractSafeFileName(arg, false))
                        if (f.exists() && f.isFile) send(writer, "213 ${f.length()}")
                        else send(writer, "550 File not found")
                    }

                    "MDTM" -> {
                        val f = File(rootDir, extractSafeFileName(arg, false))
                        if (f.exists() && f.isFile) {
                            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                            send(writer, "213 ${fmt.format(Date(f.lastModified()))}")
                        } else send(writer, "550 File not found")
                    }

                    "DELE" -> {
                        val f = File(rootDir, extractSafeFileName(arg, false))
                        if (f.exists() && f.delete()) send(writer, "250 File deleted")
                        else send(writer, "550 Delete failed")
                    }

                    "RNFR" -> {
                        val f = File(rootDir, extractSafeFileName(arg, false))
                        if (f.exists()) {
                            renameFrom = f
                            send(writer, "350 Ready for RNTO")
                        } else send(writer, "550 File not found")
                    }

                    "RNTO" -> {
                        val src = renameFrom
                        renameFrom = null
                        if (src != null && src.exists()) {
                            val dest = resolveUniqueFile(extractSafeFileName(arg, false))
                            if (src.renameTo(dest)) send(writer, "250 Rename successful")
                            else send(writer, "550 Rename failed")
                        } else send(writer, "503 Bad sequence of commands")
                    }

                    "QUIT" -> {
                        send(writer, "221 Goodbye")
                        break
                    }

                    else -> send(writer, "502 Command not implemented")
                }
            }
        } catch (_: Exception) {
            // Client disconnected
        } finally {
            closePassive()
            runCatching { control.close() }
        }
    }

    private fun extractSafeFileName(rawPath: String, forceUnique: Boolean): String {
        val base = rawPath.replace("\\", "/").substringAfterLast('/').trim()
        val sanitized = base.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        return if (sanitized.isBlank() || forceUnique) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            if (sanitized.isBlank()) "scan_$stamp.pdf" else "scan_${stamp}_$sanitized"
        } else {
            sanitized
        }
    }

    private fun resolveUniqueFile(fileName: String): File {
        var candidate = File(rootDir, fileName)
        if (!candidate.exists()) return candidate
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        candidate = File(rootDir, "${stem}_${stamp}${ext}")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(rootDir, "${stem}_${stamp}_${counter}${ext}")
            counter++
        }
        return candidate
    }
}
