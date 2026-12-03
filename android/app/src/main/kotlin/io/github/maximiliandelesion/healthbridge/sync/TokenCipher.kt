package io.github.maximiliandelesion.healthbridge.sync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Шифрование токена ПК на телефоне. */
interface TokenCipher {
    fun encrypt(plain: String): String
    /** Бросает исключение, если не расшифровывается (ключ потерян, данные испорчены). */
    fun decrypt(enc: String): String
}

/**
 * AES-256-GCM, ключ в Android Keystore (не извлекается из телефона). Формат: base64(iv(12) + шифротекст).
 * EncryptedSharedPreferences не берём: библиотека security-crypto объявлена устаревшей.
 */
object KeystoreCipher : TokenCipher {
    private const val ALIAS = "healthbridge.pc_token"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    override fun decrypt(enc: String): String {
        val data = Base64.decode(enc, Base64.NO_WRAP)
        require(data.size > 12) { "token blob too short" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        return String(c.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }
}

/**
 * Где лежит токен ПК: зашифрованный (`pc.token.enc`) или открытый (`pc.token`, версии до 0.5.0).
 * Чистая логика переноса — для юнит-тестов без Keystore.
 */
object TokenMigration {
    sealed class Outcome {
        /** Токен есть. [reEncrypted] — открытый токен зашифрован: сохранить его и удалить открытый. */
        data class Ok(val token: String, val reEncrypted: String? = null) : Outcome()
        object Missing : Outcome()
        /** Зашифрованный токен не расшифровывается — нужно сопрячь заново. */
        data class Broken(val reason: String) : Outcome()
    }

    fun resolve(plain: String?, enc: String?, cipher: TokenCipher): Outcome {
        if (enc != null) {
            return try {
                Outcome.Ok(cipher.decrypt(enc))
            } catch (e: Exception) {
                // Открытый остался (сбой между записями) — взять его и зашифровать заново.
                if (plain != null) migrate(plain, cipher) else Outcome.Broken(e.javaClass.simpleName)
            }
        }
        if (plain != null) return migrate(plain, cipher)
        return Outcome.Missing
    }

    private fun migrate(plain: String, cipher: TokenCipher): Outcome = try {
        Outcome.Ok(plain, reEncrypted = cipher.encrypt(plain))
    } catch (e: Exception) {
        Outcome.Ok(plain) // Keystore недоступен — работаем с открытым, попробуем в следующий раз
    }
}
