package com.attendance.prototype

import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.UUID

data class ScannedQr(
    val sessionId: String,
    val timeSlot: Long,
    val nonce: String,
    val qrHmac: String
)

class QrScanAnalyzer(
    private val onQrScanned: (ScannedQr) -> Unit
) : ImageAnalysis.Analyzer {

    private val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()

    private val scanner = BarcodeScanning.getClient(options)

    @Volatile
    private var alreadyTriggered = false

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (alreadyTriggered) {
            imageProxy.close()
            return
        }
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
        scanner.process(inputImage)
            .addOnSuccessListener { barcodes ->
                if (alreadyTriggered) return@addOnSuccessListener
                for (barcode in barcodes) {
                    val raw = barcode.rawValue?.trim() ?: continue
                    val parsed = parsePayload(raw) ?: continue
                    alreadyTriggered = true
                    onQrScanned(parsed)
                    break
                }
            }
            .addOnCompleteListener {
                imageProxy.close()
            }
    }

    private fun parsePayload(raw: String): ScannedQr? {
        // Primary format: sessionId|timeSlot|nonce|qrHmac
        if (raw.contains("|")) {
            val parts = raw.split("|")
            if (parts.size >= 4) {
                val sid = parts[0].trim()
                val slot = parts[1].trim().toLongOrNull() ?: return null
                val nonce = parts[2].trim()
                val hmac = parts[3].trim()
                if (sid.isNotEmpty() && hmac.isNotEmpty()) {
                    return ScannedQr(sid, slot, nonce, hmac)
                }
            }
        }
        // Fallback legacy format: QR:sessionId:timeSlot:qrHmac
        if (raw.startsWith("QR:")) {
            val parts = raw.split(":")
            if (parts.size >= 4) {
                val sid = parts[1].trim()
                val slot = parts[2].trim().toLongOrNull() ?: return null
                val hmac = parts[3].trim()
                val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
                if (sid.isNotEmpty() && hmac.isNotEmpty()) {
                    return ScannedQr(sid, slot, nonce, hmac)
                }
            }
        }
        return null
    }
}
