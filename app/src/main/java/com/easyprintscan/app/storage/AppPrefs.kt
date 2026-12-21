package com.easyprintscan.app.storage

import android.content.Context
import android.os.Environment
import com.easyprintscan.app.model.FtpConfig
import com.easyprintscan.app.model.PrintProtocol
import com.easyprintscan.app.model.PrinterProfile
import com.easyprintscan.app.model.ScanProtocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class AppPrefs(private val context: Context) {

    private val prefs = context.getSharedPreferences("easy_print_scan_prefs", Context.MODE_PRIVATE)

    fun getScansDir(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val dir = File(base, "EasyPrintScans")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getFtpConfig(): FtpConfig {
        return FtpConfig(
            port = prefs.getInt("ftp_port", 2121).coerceIn(1024, 65535),
            anonymous = prefs.getBoolean("ftp_anon", true),
            username = prefs.getString("ftp_user", "scan") ?: "scan",
            password = prefs.getString("ftp_pass", "1234") ?: "1234"
        )
    }

    fun saveFtpConfig(config: FtpConfig) {
        prefs.edit()
            .putInt("ftp_port", config.port.coerceIn(1024, 65535))
            .putBoolean("ftp_anon", config.anonymous)
            .putString("ftp_user", config.username.ifBlank { "scan" })
            .putString("ftp_pass", config.password)
            .apply()
    }

    fun getPrinters(): List<PrinterProfile> {
        val raw = prefs.getString("printers_json", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<PrinterProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val proto = runCatching { PrintProtocol.valueOf(obj.optString("protocol")) }
                    .getOrDefault(PrintProtocol.RAW_9100_PJL)
                val scanProto = runCatching { ScanProtocol.valueOf(obj.optString("scanProtocol")) }
                    .getOrDefault(ScanProtocol.FTP_SERVER)
                list.add(
                    PrinterProfile(
                        id = obj.optString("id", System.currentTimeMillis().toString() + i),
                        name = obj.optString("name", "Printer"),
                        ip = obj.optString("ip", ""),
                        protocol = proto,
                        scanProtocol = scanProto
                    )
                )
            }
            list.filter { it.ip.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun savePrinters(list: List<PrinterProfile>) {
        val arr = JSONArray()
        list.forEach { p ->
            val obj = JSONObject()
                .put("id", p.id)
                .put("name", p.name)
                .put("ip", p.ip)
                .put("protocol", p.protocol.name)
                .put("scanProtocol", p.scanProtocol.name)
            arr.put(obj)
        }
        prefs.edit().putString("printers_json", arr.toString()).apply()
    }

    fun getActivePrinterId(): String? = prefs.getString("active_printer_id", null)

    fun setActivePrinterId(id: String?) {
        prefs.edit().putString("active_printer_id", id).apply()
    }

    fun isDarkMode(): Boolean = prefs.getBoolean("dark_mode", false)

    fun setDarkMode(enabled: Boolean) {
        prefs.edit().putBoolean("dark_mode", enabled).apply()
    }

    fun isAutoPrintCopy(): Boolean = prefs.getBoolean("auto_print_copy", false)

    fun setAutoPrintCopy(enabled: Boolean) {
        prefs.edit().putBoolean("auto_print_copy", enabled).apply()
    }

    fun isPopupOnReceive(): Boolean = prefs.getBoolean("popup_on_receive", true)

    fun setPopupOnReceive(enabled: Boolean) {
        prefs.edit().putBoolean("popup_on_receive", enabled).apply()
    }
}
