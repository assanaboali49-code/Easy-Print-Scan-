package com.easyprintscan.app.scan

import com.easyprintscan.app.model.PrinterProfile
import com.easyprintscan.app.model.ScanProtocol
import java.io.File

/**
 * Modular scan contract so Phase 2 engines (eSCL, WSD / WS-Scan)
 * can plug in directly without changing the UI layer.
 */
interface ScanEngine {
    val protocol: ScanProtocol
    val isSupported: Boolean

    suspend fun pullScan(
        printer: PrinterProfile,
        outputFile: File,
        onStatus: (String) -> Unit
    ): Result<File>
}
