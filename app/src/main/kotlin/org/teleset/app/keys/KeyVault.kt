// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.keys

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import org.teleset.core.NativeCore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores small secrets encrypted by keys that live in the Android Keystore (secure
 * hardware; StrongBox when the phone has it). The raw key material never exists in
 * app storage, so copying the app's files is useless without this phone.
 */
class KeyVault(private val context: Context) {

    /**
     * Which Keystore key protects a secret.
     *
     * [CONTROLLER_IDENTITY] only works while the phone is unlocked: a locked, lost or
     * stolen controller can't decrypt its identity, so it can't connect.
     * [CONTROLLED_IDENTITY] must work while locked (the controlled phone accepts
     * sessions with its screen off). [STORE] protects the trust lists.
     */
    enum class Slot(val alias: String, val fileName: String, val unlockRequired: Boolean) {
        CONTROLLER_IDENTITY("teleset.controller.identity", "controller_identity.bin", unlockRequired = true),
        CONTROLLED_IDENTITY("teleset.controlled.identity", "controlled_identity.bin", unlockRequired = false),
        STORE("teleset.store", "", unlockRequired = false),
    }

    /** The phone is locked, so an unlock-bound key can't be used right now. */
    class LockedException(cause: Throwable) : Exception("Unlock this phone to continue", cause)

    private val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    /**
     * Returns this phone's 32-byte private identity for [slot], creating one on first
     * use. The caller should `fill(0)` the array once it's handed to the core.
     */
    fun identity(slot: Slot): ByteArray {
        require(slot != Slot.STORE)
        val file = File(context.noBackupFilesDir, slot.fileName)
        if (file.exists()) return decrypt(slot, file.readBytes())
        val fresh = NativeCore.nativeGenerateKey()
        writeAtomically(file, encrypt(slot, fresh))
        return fresh
    }

    fun publicKey(slot: Slot): ByteArray {
        val private = identity(slot)
        return try {
            NativeCore.nativePublicKey(private)
        } finally {
            private.fill(0)
        }
    }

    fun encrypt(slot: Slot, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        wrap { cipher.init(Cipher.ENCRYPT_MODE, key(slot)) }
        val ciphertext = wrap { cipher.doFinal(plaintext) }
        return cipher.iv + ciphertext
    }

    fun decrypt(slot: Slot, blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "ciphertext too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        wrap { cipher.init(Cipher.DECRYPT_MODE, key(slot), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES)) }
        return wrap { cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES) }
    }

    private inline fun <T> wrap(block: () -> T): T = try {
        block()
    } catch (e: android.security.keystore.UserNotAuthenticatedException) {
        throw LockedException(e)
    } catch (e: java.security.InvalidKeyException) {
        // Unlock-bound keys report use while locked as an invalid key.
        throw LockedException(e)
    }

    private fun key(slot: Slot): SecretKey {
        (keyStore.getEntry(slot.alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return try {
            generate(slot, strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            generate(slot, strongBox = false)
        }
    }

    private fun generate(slot: Slot, strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(slot.alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUnlockedDeviceRequired(slot.unlockRequired)
            .setIsStrongBoxBacked(strongBox)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        /** Writes via a temp file and rename, so a crash can't leave a half-written secret. */
        fun writeAtomically(file: File, data: ByteArray) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.outputStream().use {
                it.write(data)
                it.fd.sync()
            }
            check(tmp.renameTo(file)) { "could not replace ${file.name}" }
        }
    }
}
