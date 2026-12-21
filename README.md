# Easy Print & Scan (v1.0.0)

Native Kotlin Android app (`com.easyprintscan.app`) built via GitHub Actions.

## Features (v1.0)
- **Print Engine (`PrintEngine.kt`)**: Raw 9100 (No PJL), Raw 9100 + PJL, and IPP 631 (with `0x0507` busy retry).
- **100% Lossless Quality**: PDF files are streamed as raw original bytes with zero re-encoding. Images are composed at full resolution via `PdfComposer`.
- **Embedded FTP Server (`EmbeddedFtpServer.kt`)**: Lightweight RFC 959 FTP server (`PASV`, `EPSV`, `PORT`, binary streaming, unique filenames) running in a Foreground Service on port `2121` (configurable, Anonymous or User/Pass).
- **Copy (`FTP → Print`)**: Instant preview dialog on scan receive or optional Auto-Print straight to the active printer.
- **My Printers**: Manual IP profiles + manual mDNS discovery (`_ipp._tcp.`).
- **Dark Mode**: Day/Night toggle built in.
- **Phase 2 Ready**: `ScanEngine.kt` interface prepared for drop-in `eSCL` and `WSD (WS-Scan)` engines.

## Build via GitHub Actions
1. Upload all files inside this folder to your GitHub repository (keeping the `.github/workflows/android.yml` file).
2. Push to `main` (or trigger **Actions → Build Android APK → Run workflow**).
3. Download `EasyPrintAndScan-Debug-APK` from the completed run artifacts.
