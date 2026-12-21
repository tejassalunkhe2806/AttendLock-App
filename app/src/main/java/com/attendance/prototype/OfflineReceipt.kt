package com.attendance.prototype

import android.util.Base64
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class ParsedReceipt(
    val sessionId: String,
    val rollNo: String,
    val timeSlot: Long,
    val nonce: String,
    val qrHmac: String,
    val bleTokenHex: String,
    val bleRssi: Int?,
    val scanTimestampMs: Long,
    val isOffline: Boolean,
    val signatureBase64: String
)

object OfflineReceipt {
    private const val VERSION = "v1"

    fun format(scan: ScanEntity): String {
        val flag = if (scan.isOffline) "1" else "0"
        val rssi = scan.bleRssi?.toString().orEmpty()
        return listOf(
            VERSION,
            scan.sessionId.trim(),
            scan.studentId.trim().uppercase(),
            scan.timeSlot.toString(),
            scan.nonce.trim(),
            scan.qrHmac.trim().lowercase(),
            scan.bleTokenHex.trim().lowercase(),
            rssi,
            scan.scanTimestampMs.toString(),
            flag,
            scan.signatureBase64.trim()
        ).joinToString("|")
    }

    fun parse(raw: String): ParsedReceipt? {
        val parts = raw.trim().split('|')
        if (parts.size != 11 || parts[0] != VERSION) return null
        val sessionId = parts[1].trim()
        val rollNo = parts[2].trim().uppercase()
        val timeSlot = parts[3].toLongOrNull() ?: return null
        val nonce = parts[4].trim()
        val qrHmac = parts[5].trim().lowercase()
        val bleTokenHex = parts[6].trim().lowercase()
        val bleRssi = parts[7].trim().toIntOrNull()
        val scanTimestampMs = parts[8].toLongOrNull() ?: return null
        val isOffline = when (parts[9].trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> return null
        }
        val signatureBase64 = parts[10].trim()
        if (sessionId.isEmpty() || rollNo.isEmpty() || signatureBase64.isEmpty()) return null
        return ParsedReceipt(
            sessionId = sessionId,
            rollNo = rollNo,
            timeSlot = timeSlot,
            nonce = nonce,
            qrHmac = qrHmac,
            bleTokenHex = bleTokenHex,
            bleRssi = bleRssi,
            scanTimestampMs = scanTimestampMs,
            isOffline = isOffline,
            signatureBase64 = signatureBase64
        )
    }

    fun secretBytes(secretHex: String): ByteArray {
        val clean = secretHex.trim()
        if (clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
        return clean.toByteArray(Charsets.UTF_8)
    }

    fun verifyQrHmac(secretHex: String, sessionId: String, timeSlot: Long, nonce: String, qrHmac: String): Boolean {
        val provided = qrHmac.trim().lowercase()
        if (provided.length != 16) return false
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secretBytes(secretHex), "HmacSHA256"))
        val digest = mac.doFinal("QR:$sessionId:$timeSlot:$nonce".toByteArray(Charsets.UTF_8))
        val expected = digest.joinToString("") { "%02x".format(it) }.take(16)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8)
        )
    }

    fun verifyBleToken(secretHex: String, sessionId: String, timeSlot: Long, bleTokenHex: String): Boolean {
        val target = bleTokenHex.trim().lowercase()
        if (target.length != 32) return false
        val targetBytes = target.toByteArray(Charsets.UTF_8)
        val keySpec = SecretKeySpec(secretBytes(secretHex), "HmacSHA256")
        for (slot in (timeSlot - 2)..(timeSlot + 2)) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(keySpec)
            val digest = mac.doFinal("BLE:$sessionId:$slot".toByteArray(Charsets.UTF_8))
            val expected = digest.copyOfRange(0, 16).joinToString("") { "%02x".format(it) }.toByteArray(Charsets.UTF_8)
            if (MessageDigest.isEqual(expected, targetBytes)) return true
        }
        return false
    }

    fun verifyStudentSignature(
        publicKeyBase64: String,
        sessionId: String,
        rollNo: String,
        timeSlot: Long,
        scanTimestampMs: Long,
        bleTokenHex: String,
        isOffline: Boolean,
        signatureBase64: String
    ): Boolean {
        return try {
            val canonical = "$sessionId|${rollNo.trim().uppercase()}|$timeSlot|$scanTimestampMs|${bleTokenHex.trim().lowercase()}|$isOffline"
            val keyBytes = Base64.decode(publicKeyBase64.trim(), Base64.DEFAULT)
            val pubKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(pubKey)
            sig.update(canonical.toByteArray(Charsets.UTF_8))
            sig.verify(Base64.decode(signatureBase64.trim(), Base64.DEFAULT))
        } catch (_: Exception) {
            false
        }
    }

    fun toOfflineScanDto(receipt: ParsedReceipt): OfflineScanDto {
        return OfflineScanDto(
            localId = "${receipt.sessionId}_${receipt.rollNo}",
            studentId = receipt.rollNo,
            rollNo = receipt.rollNo,
            sessionId = receipt.sessionId,
            timeSlot = receipt.timeSlot,
            nonce = receipt.nonce,
            qrHmac = receipt.qrHmac,
            bleTokenHex = receipt.bleTokenHex,
            bleRssi = receipt.bleRssi,
            scanTimestampMs = receipt.scanTimestampMs,
            latitude = 0.0,
            longitude = 0.0,
            signatureBase64 = receipt.signatureBase64,
            isOffline = receipt.isOffline
        )
    }
}