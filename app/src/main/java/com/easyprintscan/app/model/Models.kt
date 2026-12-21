package com.easyprintscan.app.model

enum class PrintProtocol(val label: String, val defaultPort: Int) {
    RAW_9100("Raw 9100 (مباشر بدون PJL)", 9100),
    RAW_9100_PJL("Raw 9100 + PJL (مع خيارات)", 9100),
    IPP_631("IPP 631 (القياسي)", 631)
}

enum class ColorMode(val label: String) {
    AUTO("أوتوماتيك"),
    COLOR("ألوان"),
    MONO("أبيض وأسود")
}

enum class DuplexMode(val label: String) {
    SINGLE("وش واحد"),
    DUPLEX_LONG("وش وضهر (طولي)"),
    DUPLEX_SHORT("وش وضهر (عرضي)")
}

enum class PaperSize(val label: String, val widthPt: Int, val heightPt: Int, val ippName: String, val pjlName: String) {
    A4("A4", 595, 842, "iso_a4_210x297mm", "A4"),
    A3("A3", 842, 1191, "iso_a3_297x420mm", "A3")
}

enum class ScanProtocol(val label: String) {
    FTP_SERVER("FTP Server مدمج (الكل)"),
    ESCL("eSCL مباشر (قريباً)"),
    WSD("WSD / WS-Scan (قريباً)")
}

data class PrinterProfile(
    val id: String,
    val name: String,
    val ip: String,
    val protocol: PrintProtocol = PrintProtocol.RAW_9100_PJL,
    val scanProtocol: ScanProtocol = ScanProtocol.FTP_SERVER
) {
    fun displayTitle(): String = "$name ($ip)"
}

data class PrintJobOptions(
    val copies: Int = 1,
    val colorMode: ColorMode = ColorMode.AUTO,
    val duplexMode: DuplexMode = DuplexMode.SINGLE,
    val paperSize: PaperSize = PaperSize.A4,
    val protocol: PrintProtocol = PrintProtocol.RAW_9100_PJL
)

data class FtpConfig(
    val port: Int = 2121,
    val anonymous: Boolean = true,
    val username: String = "scan",
    val password: String = "1234"
)
