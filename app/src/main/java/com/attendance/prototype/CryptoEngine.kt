package com.attendance.prototype

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object CryptoEngine {
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "attendlock_device_binding_v1"

    fun ensureDeviceKeyExists() {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) return

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .build()

        kpg.initialize(spec)
        kpg.generateKeyPair()
    }

    fun generateAttestedKeyAndGetChain(challengeBase64: String): Pair<String, List<String>> {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS)
        }

        val challengeBytes = Base64.decode(challengeBase64, Base64.NO_WRAP)
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE_PROVIDER)

        try {
            val builder = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setAttestationChallenge(challengeBytes)
            }
            kpg.initialize(builder.build())
            kpg.generateKeyPair()
        } catch (_: Exception) {
            val fallbackSpec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
            kpg.initialize(fallbackSpec)
            kpg.generateKeyPair()
        }

        val reloaded = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val pubKey = reloaded.getCertificate(KEY_ALIAS).publicKey
        val pubBase64 = Base64.encodeToString(pubKey.encoded, Base64.NO_WRAP)
        val chain = reloaded.getCertificateChain(KEY_ALIAS)
            ?.map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) }
            ?: emptyList()
        return pubBase64 to chain
    }

    fun getPublicKeyBase64(): String {
        ensureDeviceKeyExists()
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val pubKey = ks.getCertificate(KEY_ALIAS).publicKey
        return Base64.encodeToString(pubKey.encoded, Base64.NO_WRAP)
    }

    fun signWithDeviceKey(payload: String): String {
        ensureDeviceKeyExists()
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val privKey = ks.getKey(KEY_ALIAS, null) as PrivateKey
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privKey)
            update(payload.toByteArray(Charsets.UTF_8))
        }
        return Base64.encodeToString(sig.sign(), Base64.NO_WRAP)
    }

    fun computeHmacHex16(secretHex: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(OfflineReceipt.secretBytes(secretHex), "HmacSHA256"))
        val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    fun computeHmacBytes16(secretHex: String, message: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(OfflineReceipt.secretBytes(secretHex), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(Charsets.UTF_8)).copyOfRange(0, 16)
    }
}