package com.easyprintscan.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.easyprintscan.app.databinding.ActivityMainBinding
import com.easyprintscan.app.ftp.FtpEvents
import com.easyprintscan.app.ftp.FtpServerService
import com.easyprintscan.app.model.ColorMode
import com.easyprintscan.app.model.DuplexMode
import com.easyprintscan.app.model.FtpConfig
import com.easyprintscan.app.model.PaperSize
import com.easyprintscan.app.model.PrintJobOptions
import com.easyprintscan.app.model.PrintProtocol
import com.easyprintscan.app.model.PrinterProfile
import com.easyprintscan.app.print.PdfComposer
import com.easyprintscan.app.print.PrintEngine
import com.easyprintscan.app.storage.AppPrefs
import com.easyprintscan.app.ui.ScanFilesAdapter
import com.easyprintscan.app.util.NetworkUtils
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var scansAdapter: ScanFilesAdapter

    private var printCopies = 1
    private var copyCopies = 1
    private var selectedPdfUri: Uri? = null
    private var selectedImageUris: List<Uri> = emptyList()
    private var filePendingSaveAs: File? = null

    private val pickPdfLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            selectedPdfUri = uri
            selectedImageUris = emptyList()
            binding.tvSelectedFiles.text = "ملف PDF: ${queryDisplayName(uri)}"
            setStatus("تم اختيار PDF (سيُرسل بجودته الأصلية دون إعادة ضغط).")
        }
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            selectedImageUris = uris
            selectedPdfUri = null
            binding.tvSelectedFiles.text = "صور مختارة: ${uris.size} صورة (دقة كاملة)"
            setStatus("تم اختيار ${uris.size} صورة.")
        }
    }

    private val saveAsLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri ->
        val src = filePendingSaveAs
        filePendingSaveAs = null
        if (destUri != null && src != null && src.exists()) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(destUri)?.use { out ->
                        src.inputStream().use { inp -> inp.copyTo(out) }
                    }
                }.onSuccess {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "تم حفظ الملف بنجاح", Toast.LENGTH_SHORT).show()
                        setStatus("تم حفظ: ${src.name}")
                    }
                }.onFailure { e ->
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "فشل الحفظ: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional notification permission on Android 13+ */ }

    private val ftpStateListener: (Boolean) -> Unit = { running ->
        runOnUiThread { updateFtpUi(running) }
    }

    private val ftpLogListener: (String) -> Unit = { msg ->
        runOnUiThread { setStatus(msg) }
    }

    private val ftpFileListener: (File) -> Unit = { file ->
        runOnUiThread {
            refreshScansList()
            val active = getActivePrinter()
            if (prefs.isAutoPrintCopy() && active != null && file.name.endsWith(".pdf", ignoreCase = true)) {
                setStatus("طباعة تلقائية للملف الواصل: ${file.name} ...")
                sendScanFileToPrinter(file, active, buildCopyOptions(active))
            } else if (prefs.isPopupOnReceive()) {
                showScanPreviewDialog(file)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPrefs(this)
        AppCompatDelegate.setDefaultNightMode(
            if (prefs.isDarkMode()) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupTopBar()
        setupBottomNav()
        setupSpinners()
        setupPrintTab()
        setupScanTab()
        setupCopyTab()

        updateActivePrinterHeader()
        updateFtpUi(FtpEvents.isRunning)
        refreshScansList()
    }

    override fun onStart() {
        super.onStart()
        FtpEvents.stateListeners.add(ftpStateListener)
        FtpEvents.logListeners.add(ftpLogListener)
        FtpEvents.fileListeners.add(ftpFileListener)
        updateFtpUi(FtpEvents.isRunning)
        refreshScansList()
    }

    override fun onStop() {
        FtpEvents.stateListeners.remove(ftpStateListener)
        FtpEvents.logListeners.remove(ftpLogListener)
        FtpEvents.fileListeners.remove(ftpFileListener)
        super.onStop()
    }

    private fun setupTopBar() {
        binding.btnDarkMode.text = if (prefs.isDarkMode()) "☀" else "🌙"
        binding.btnDarkMode.setOnClickListener {
            val next = !prefs.isDarkMode()
            prefs.setDarkMode(next)
            AppCompatDelegate.setDefaultNightMode(
                if (next) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }
        binding.btnManagePrinters.setOnClickListener { showPrintersDialog() }
        binding.tvActivePrinter.setOnClickListener { showPrintersDialog() }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.sectionPrint.visibility = View.GONE
            binding.sectionScan.visibility = View.GONE
            binding.sectionCopy.visibility = View.GONE
            when (item.itemId) {
                R.id.nav_print -> binding.sectionPrint.visibility = View.VISIBLE
                R.id.nav_scan -> {
                    binding.sectionScan.visibility = View.VISIBLE
                    updateFtpUi(FtpEvents.isRunning)
                    refreshScansList()
                }
                R.id.nav_copy -> binding.sectionCopy.visibility = View.VISIBLE
            }
            true
        }
    }

    private fun setupSpinners() {
        val colorItems = ColorMode.values().map { it.label }
        val duplexItems = DuplexMode.values().map { it.label }
        val paperItems = PaperSize.values().map { it.label }
        val protoItems = PrintProtocol.values().map { it.label }

        binding.spPrintColor.adapter = simpleAdapter(colorItems)
        binding.spPrintDuplex.adapter = simpleAdapter(duplexItems)
        binding.spPrintPaper.adapter = simpleAdapter(paperItems)
        binding.spPrintProtocol.adapter = simpleAdapter(protoItems)

        binding.spCopyColor.adapter = simpleAdapter(colorItems)
        binding.spCopyDuplex.adapter = simpleAdapter(duplexItems)
        binding.spCopyPaper.adapter = simpleAdapter(paperItems)
    }

    private fun simpleAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
    }

    private fun setupPrintTab() {
        binding.btnPickPdf.setOnClickListener {
            pickPdfLauncher.launch(arrayOf("application/pdf"))
        }
        binding.btnPickImages.setOnClickListener {
            pickImagesLauncher.launch(arrayOf("image/*"))
        }
        binding.btnPrintCopiesMinus.setOnClickListener {
            if (printCopies > 1) printCopies--
            binding.tvPrintCopies.text = printCopies.toString()
        }
        binding.btnPrintCopiesPlus.setOnClickListener {
            if (printCopies < 999) printCopies++
            binding.tvPrintCopies.text = printCopies.toString()
        }
        binding.btnPrintNow.setOnClickListener { executePrintJob() }
    }

    private fun setupScanTab() {
        scansAdapter = ScanFilesAdapter(
            onPreview = { file -> showScanPreviewDialog(file) },
            onQuickPrint = { file ->
                val printer = getActivePrinter()
                if (printer == null) {
                    Toast.makeText(this, "اختر ماكينة أولاً من زر الماكينات بالأعلى", Toast.LENGTH_SHORT).show()
                    showPrintersDialog()
                } else {
                    sendScanFileToPrinter(file, printer, buildCopyOptions(printer))
                }
            }
        )
        binding.rvScans.layoutManager = LinearLayoutManager(this)
        binding.rvScans.adapter = scansAdapter

        binding.btnToggleFtp.setOnClickListener {
            if (FtpEvents.isRunning) stopFtpService() else startFtpService()
        }
        binding.btnFtpSettings.setOnClickListener { showFtpSettingsDialog() }
        binding.btnCopyFtpInfo.setOnClickListener { copyFtpInfoToClipboard() }
        binding.btnRefreshScans.setOnClickListener { refreshScansList() }
    }

    private fun setupCopyTab() {
        binding.swAutoPrintCopy.isChecked = prefs.isAutoPrintCopy()
        binding.swPopupOnReceive.isChecked = prefs.isPopupOnReceive()

        binding.swAutoPrintCopy.setOnCheckedChangeListener { _, checked ->
            prefs.setAutoPrintCopy(checked)
        }
        binding.swPopupOnReceive.setOnCheckedChangeListener { _, checked ->
            prefs.setPopupOnReceive(checked)
        }
        binding.btnCopyCopiesMinus.setOnClickListener {
            if (copyCopies > 1) copyCopies--
            binding.tvCopyCopies.text = copyCopies.toString()
        }
        binding.btnCopyCopiesPlus.setOnClickListener {
            if (copyCopies < 999) copyCopies++
            binding.tvCopyCopies.text = copyCopies.toString()
        }
        binding.btnCopyStartServer.setOnClickListener {
            if (getActivePrinter() == null) {
                Toast.makeText(this, "اختر ماكينة الطباعة أولاً", Toast.LENGTH_SHORT).show()
                showPrintersDialog()
                return@setOnClickListener
            }
            if (!FtpEvents.isRunning) startFtpService()
            binding.bottomNav.selectedItemId = R.id.nav_scan
        }
    }

    private fun executePrintJob() {
        val printer = getActivePrinter()
        if (printer == null) {
            Toast.makeText(this, "اختر ماكينة أولاً", Toast.LENGTH_SHORT).show()
            showPrintersDialog()
            return
        }
        val pdfUri = selectedPdfUri
        val imgs = selectedImageUris
        if (pdfUri == null && imgs.isEmpty()) {
            Toast.makeText(this, "اختر ملف PDF أو صور أولاً", Toast.LENGTH_SHORT).show()
            return
        }

        val options = PrintJobOptions(
            copies = printCopies,
            colorMode = ColorMode.values()[binding.spPrintColor.selectedItemPosition],
            duplexMode = DuplexMode.values()[binding.spPrintDuplex.selectedItemPosition],
            paperSize = PaperSize.values()[binding.spPrintPaper.selectedItemPosition],
            protocol = PrintProtocol.values()[binding.spPrintProtocol.selectedItemPosition]
        )

        binding.btnPrintNow.isEnabled = false
        setStatus("جاري تجهيز الملف بجودته الأصلية...")

        lifecycleScope.launch {
            var tempFile: File? = null
            try {
                val pdfToSend = withContext(Dispatchers.IO) {
                    if (pdfUri != null) {
                        val out = File(cacheDir, "print_raw_${System.currentTimeMillis()}.pdf")
                        contentResolver.openInputStream(pdfUri)?.use { inp ->
                            FileOutputStream(out).use { fos -> inp.copyTo(fos) }
                        } ?: throw IllegalStateException("تعذر قراءة ملف PDF")
                        out
                    } else {
                        val out = File(cacheDir, "print_imgs_${System.currentTimeMillis()}.pdf")
                        PdfComposer.composeImagesToPdf(this@MainActivity, imgs, options.paperSize, out)
                    }
                }
                tempFile = pdfToSend

                val res = PrintEngine.sendPdf(printer, pdfToSend, options) { msg ->
                    runOnUiThread { setStatus(msg) }
                }
                res.onSuccess {
                    Toast.makeText(this@MainActivity, "تم إرسال أمر الطباعة", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    setStatus("خطأ في الطباعة: ${e.message}")
                    Toast.makeText(this@MainActivity, "فشل الإرسال: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                setStatus("خطأ: ${e.message}")
                Toast.makeText(this@MainActivity, "خطأ: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                tempFile?.delete()
                binding.btnPrintNow.isEnabled = true
            }
        }
    }

    private fun sendScanFileToPrinter(file: File, printer: PrinterProfile, options: PrintJobOptions) {
        if (!file.exists()) return
        setStatus("جاري إرسال ${file.name} إلى ${printer.name} ...")
        lifecycleScope.launch {
            var tempFile: File? = null
            try {
                val pdfFile = if (file.name.endsWith(".pdf", ignoreCase = true)) {
                    file
                } else {
                    // Lossless wrap for image scans (JPG/PNG)
                    val out = File(cacheDir, "copy_img_${System.currentTimeMillis()}.pdf")
                    tempFile = out
                    withContext(Dispatchers.IO) {
                        PdfComposer.composeImagesToPdf(
                            this@MainActivity,
                            listOf(Uri.fromFile(file)),
                            options.paperSize,
                            out
                        )
                    }
                }
                val res = PrintEngine.sendPdf(printer, pdfFile, options) { msg ->
                    runOnUiThread { setStatus(msg) }
                }
                res.onSuccess {
                    Toast.makeText(this@MainActivity, "تم إرسال النسخة للطباعة", Toast.LENGTH_SHORT).show()
                }.onFailure { e ->
                    setStatus("خطأ في الطباعة: ${e.message}")
                    Toast.makeText(this@MainActivity, "فشل الإرسال: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                tempFile?.delete()
            }
        }
    }

    private fun buildCopyOptions(printer: PrinterProfile): PrintJobOptions {
        return PrintJobOptions(
            copies = copyCopies,
            colorMode = ColorMode.values()[binding.spCopyColor.selectedItemPosition],
            duplexMode = DuplexMode.values()[binding.spCopyDuplex.selectedItemPosition],
            paperSize = PaperSize.values()[binding.spCopyPaper.selectedItemPosition],
            protocol = printer.protocol
        )
    }

    private fun startFtpService() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        val intent = Intent(this, FtpServerService::class.java).apply {
            action = FtpServerService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopFtpService() {
        val intent = Intent(this, FtpServerService::class.java).apply {
            action = FtpServerService.ACTION_STOP
        }
        startService(intent)
    }

    private fun updateFtpUi(running: Boolean) {
        val cfg = prefs.getFtpConfig()
        val ip = NetworkUtils.getLocalIpv4Address()
        binding.tvFtpAddress.text = "ftp://$ip:${cfg.port}"
        binding.tvFtpAuthInfo.text = if (cfg.anonymous) {
            "الدخول: مفتوح (Anonymous)"
        } else {
            "المستخدم: ${cfg.username}  |  الباسورد: ${cfg.password}"
        }
        if (running) {
            binding.tvFtpStatusBadge.text = "● خادم FTP يعمل الآن"
            binding.tvFtpStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.eps_success))
            binding.btnToggleFtp.text = "إيقاف خادم FTP"
            binding.btnToggleFtp.setBackgroundColor(ContextCompat.getColor(this, R.color.eps_danger))
        } else {
            binding.tvFtpStatusBadge.text = "● خادم FTP متوقف"
            binding.tvFtpStatusBadge.setTextColor(ContextCompat.getColor(this, R.color.eps_danger))
            binding.btnToggleFtp.text = "تشغيل خادم FTP"
            binding.btnToggleFtp.setBackgroundColor(ContextCompat.getColor(this, R.color.eps_secondary))
        }
    }

    private fun copyFtpInfoToClipboard() {
        val cfg = prefs.getFtpConfig()
        val ip = NetworkUtils.getLocalIpv4Address()
        val text = if (cfg.anonymous) {
            "IP: $ip\nPort: ${cfg.port}\nAuth: Anonymous"
        } else {
            "IP: $ip\nPort: ${cfg.port}\nUser: ${cfg.username}\nPass: ${cfg.password}"
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("FTP Info", text))
        Toast.makeText(this, "تم نسخ بيانات FTP", Toast.LENGTH_SHORT).show()
    }

    private fun refreshScansList() {
        val files = prefs.getScansDir().listFiles()
            ?.filter { it.isFile }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        scansAdapter.submit(files)
        binding.tvEmptyScans.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        binding.tvScansHeader.text = "ملفات الـ Scan المستقبلة (${files.size})"
    }

    private fun showScanPreviewDialog(file: File) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_scan_preview, null)
        val tvTitle = view.findViewById<TextView>(R.id.tvPreviewTitle)
        val tvSub = view.findViewById<TextView>(R.id.tvPreviewSubtitle)
        val ivPreview = view.findViewById<ImageView>(R.id.ivPreview)
        val layoutSwitcher = view.findViewById<LinearLayout>(R.id.layoutPageSwitcher)
        val btnPrev = view.findViewById<MaterialButton>(R.id.btnPrevPage)
        val btnNext = view.findViewById<MaterialButton>(R.id.btnNextPage)
        val tvPage = view.findViewById<TextView>(R.id.tvPageIndicator)

        tvTitle.text = file.name
        tvSub.text = "${NetworkUtils.formatFileSize(file.length())}  •  جودة أصلية محفوظة"

        var pdfRenderer: PdfRenderer? = null
        var pfd: ParcelFileDescriptor? = null
        var currentPage = 0

        fun renderPdfPage(index: Int) {
            val r = pdfRenderer ?: return
            if (index !in 0 until r.pageCount) return
            currentPage = index
            val page = r.openPage(index)
            val bmp = Bitmap.createBitmap(
                page.width.coerceAtMost(1000),
                (page.height.toFloat() * (page.width.coerceAtMost(1000).toFloat() / page.width.toFloat())).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            page.close()
            ivPreview.setImageBitmap(bmp)
            tvPage.text = "${currentPage + 1} / ${r.pageCount}"
        }

        if (file.name.endsWith(".pdf", ignoreCase = true)) {
            runCatching {
                pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                pdfRenderer = PdfRenderer(pfd!!)
                if (pdfRenderer!!.pageCount > 1) {
                    layoutSwitcher.visibility = View.VISIBLE
                    btnPrev.setOnClickListener { renderPdfPage(currentPage - 1) }
                    btnNext.setOnClickListener { renderPdfPage(currentPage + 1) }
                }
                renderPdfPage(0)
            }
        } else {
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                ivPreview.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath, opts))
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setNegativeButton("إغلاق", null)
            .create()

        dialog.setOnDismissListener {
            runCatching { pdfRenderer?.close() }
            runCatching { pfd?.close() }
        }

        view.findViewById<MaterialButton>(R.id.btnActionPrint).setOnClickListener {
            val printer = getActivePrinter()
            if (printer == null) {
                Toast.makeText(this, "اختر ماكينة أولاً", Toast.LENGTH_SHORT).show()
                showPrintersDialog()
            } else {
                sendScanFileToPrinter(file, printer, buildCopyOptions(printer))
                dialog.dismiss()
            }
        }
        view.findViewById<MaterialButton>(R.id.btnActionShare).setOnClickListener {
            shareFile(file)
        }
        view.findViewById<MaterialButton>(R.id.btnActionOpen).setOnClickListener {
            openFile(file)
        }
        view.findViewById<MaterialButton>(R.id.btnActionSaveAs).setOnClickListener {
            filePendingSaveAs = file
            saveAsLauncher.launch(file.name)
        }
        view.findViewById<MaterialButton>(R.id.btnActionDelete).setOnClickListener {
            file.delete()
            refreshScansList()
            dialog.dismiss()
            setStatus("تم حذف: ${file.name}")
        }

        dialog.show()
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val mime = if (file.name.endsWith(".pdf", true)) "application/pdf" else "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "مشاركة الملف"))
    }

    private fun openFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val mime = if (file.name.endsWith(".pdf", true)) "application/pdf" else "image/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, "لا يوجد تطبيق مناسب لفتح هذا الملف", Toast.LENGTH_SHORT).show() }
    }

    private fun showFtpSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_ftp_settings, null)
        val etPort = view.findViewById<EditText>(R.id.etFtpPort)
        val swAnon = view.findViewById<SwitchMaterial>(R.id.swFtpAnonymous)
        val etUser = view.findViewById<EditText>(R.id.etFtpUser)
        val etPass = view.findViewById<EditText>(R.id.etFtpPass)

        val cfg = prefs.getFtpConfig()
        etPort.setText(cfg.port.toString())
        swAnon.isChecked = cfg.anonymous
        etUser.setText(cfg.username)
        etPass.setText(cfg.password)
        etUser.isEnabled = !cfg.anonymous
        etPass.isEnabled = !cfg.anonymous

        swAnon.setOnCheckedChangeListener { _, checked ->
            etUser.isEnabled = !checked
            etPass.isEnabled = !checked
        }

        AlertDialog.Builder(this)
            .setTitle("إعدادات خادم FTP")
            .setView(view)
            .setPositiveButton("حفظ") { _, _ ->
                val newPort = etPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: 2121
                prefs.saveFtpConfig(
                    FtpConfig(
                        port = newPort,
                        anonymous = swAnon.isChecked,
                        username = etUser.text.toString().trim().ifBlank { "scan" },
                        password = etPass.text.toString()
                    )
                )
                updateFtpUi(FtpEvents.isRunning)
                if (FtpEvents.isRunning) {
                    stopFtpService()
                    startFtpService()
                }
                setStatus("تم تحديث إعدادات FTP (بورت $newPort).")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun getActivePrinter(): PrinterProfile? {
        val list = prefs.getPrinters()
        val id = prefs.getActivePrinterId()
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    private fun updateActivePrinterHeader() {
        val p = getActivePrinter()
        binding.tvActivePrinter.text = p?.displayTitle() ?: "لا توجد ماكينة محددة — اضغط للاختيار"
        if (p != null) {
            binding.spPrintProtocol.setSelection(p.protocol.ordinal)
        }
    }

    private fun showPrintersDialog() {
        val printers = prefs.getPrinters().toMutableList()
        val labels = printers.map { "${it.name} — ${it.ip} (${it.protocol.name})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("ماكيناتي (My Printers)")
            .setItems(labels) { _, which ->
                val chosen = printers[which]
                prefs.setActivePrinterId(chosen.id)
                updateActivePrinterHeader()
                setStatus("تم اختيار: ${chosen.displayTitle()}")
            }
            .setPositiveButton("إضافة يدوية") { _, _ -> showAddPrinterDialog() }
            .setNeutralButton("بحث mDNS") { _, _ -> discoverPrintersMdns() }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun showAddPrinterDialog(prefillName: String = "", prefillIp: String = "") {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_printer, null)
        val etName = view.findViewById<EditText>(R.id.etPrinterName)
        val etIp = view.findViewById<EditText>(R.id.etPrinterIp)
        val spProto = view.findViewById<Spinner>(R.id.spNewPrinterProtocol)

        etName.setText(prefillName)
        etIp.setText(prefillIp)
        spProto.adapter = simpleAdapter(PrintProtocol.values().map { it.label })

        AlertDialog.Builder(this)
            .setTitle("إضافة ماكينة جديدة")
            .setView(view)
            .setPositiveButton("حفظ") { _, _ ->
                val ip = etIp.text.toString().trim()
                if (ip.isBlank()) {
                    Toast.makeText(this, "أدخل عنوان IP صحيح", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val name = etName.text.toString().trim().ifBlank { "Printer $ip" }
                val proto = PrintProtocol.values()[spProto.selectedItemPosition]
                val list = prefs.getPrinters().toMutableList()
                val newPrinter = PrinterProfile(UUID.randomUUID().toString(), name, ip, proto)
                list.add(newPrinter)
                prefs.savePrinters(list)
                prefs.setActivePrinterId(newPrinter.id)
                updateActivePrinterHeader()
                setStatus("تمت إضافة: ${newPrinter.displayTitle()}")
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun discoverPrintersMdns() {
        val nsd = getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = mutableListOf<Pair<String, String>>()
        val seen = mutableSetOf<String>()
        setStatus("جاري البحث عن الطابعات عبر mDNS...")

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val ip = info.host?.hostAddress ?: return
                        if (seen.add(ip)) {
                            found.add(info.serviceName to ip)
                        }
                    }
                })
            }
        }

        runCatching { nsd.discoverServices("_ipp._tcp.", NsdManager.PROTOCOL_DNS_SD, listener) }
        binding.root.postDelayed({
            runCatching { nsd.stopServiceDiscovery(listener) }
            if (found.isEmpty()) {
                setStatus("لم يتم العثور على طابعات mDNS — يمكنك الإضافة يدوياً بالـ IP.")
                Toast.makeText(this, "لم يتم العثور على طابعات mDNS", Toast.LENGTH_SHORT).show()
                return@postDelayed
            }
            val names = found.map { "${it.first} (${it.second})" }.toTypedArray()
            val checked = BooleanArray(names.size)
            AlertDialog.Builder(this)
                .setTitle("اختر الطابعات التي تريد إضافتها")
                .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                    checked[which] = isChecked
                }
                .setPositiveButton("إضافة المحدد") { _, _ ->
                    val list = prefs.getPrinters().toMutableList()
                    var lastAdded: PrinterProfile? = null
                    found.forEachIndexed { idx, pair ->
                        if (checked[idx] && list.none { it.ip == pair.second }) {
                            val p = PrinterProfile(
                                UUID.randomUUID().toString(),
                                pair.first,
                                pair.second,
                                PrintProtocol.IPP_631
                            )
                            list.add(p)
                            lastAdded = p
                        }
                    }
                    prefs.savePrinters(list)
                    if (lastAdded != null) prefs.setActivePrinterId(lastAdded!!.id)
                    updateActivePrinterHeader()
                    setStatus("تم تحديث قائمة الماكينات.")
                }
                .setNegativeButton("إلغاء", null)
                .show()
        }, 3500)
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: "document.pdf"
        }
        return uri.lastPathSegment ?: "document.pdf"
    }

    private fun setStatus(msg: String) {
        binding.tvStatusBar.text = msg
    }
}
