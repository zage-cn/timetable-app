package io.github.zagecn.timetable.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本地加密的唯一入口：AES-256-GCM + Android Keystore。
 *
 * 关键点：
 * 1. 密钥在 Keystore 内生成，`SecretKey` 无法导出，App 进程只拿到"句柄"；
 * 2. 每次加密使用随机 IV（12 字节），随密文一起存；
 * 3. AAD 绑定"文件名 + 版本"，密文被挪到别的文件里解密会直接失败，防替换；
 * 4. 文件头写入魔数与版本号，便于将来换算法时平滑迁移。
 *
 * 信封格式（大端无关，按字节顺序）：
 * ```
 * 0..3   magic "TBL1"
 * 4      version = 1
 * 5      iv 长度（12）
 * 6..17  iv
 * 18..   ciphertext + 16 字节 GCM tag
 * ```
 */
class CryptoBox(private val keyAlias: String = DEFAULT_ALIAS) {

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }
    }

    @Synchronized
    fun masterKey(): SecretKey {
        (keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun encrypt(plain: ByteArray, aad: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val body = cipher.doFinal(plain)

        val out = ByteArray(HEADER_SIZE + iv.size + body.size)
        MAGIC.copyInto(out, 0)
        out[4] = VERSION
        out[5] = iv.size.toByte()
        iv.copyInto(out, HEADER_SIZE)
        body.copyInto(out, HEADER_SIZE + iv.size)
        return out
    }

    fun decrypt(envelope: ByteArray, aad: String): ByteArray {
        require(envelope.size > HEADER_SIZE + 16) { "密文长度异常" }
        require(MAGIC.indices.all { envelope[it] == MAGIC[it] }) { "不是本应用生成的密文" }
        require(envelope[4] == VERSION) { "不支持的密文版本：${envelope[4]}" }

        val ivLength = envelope[5].toInt() and 0xFF
        require(ivLength in 12..16) { "IV 长度异常" }
        val iv = envelope.copyOfRange(HEADER_SIZE, HEADER_SIZE + ivLength)
        val body = envelope.copyOfRange(HEADER_SIZE + ivLength, envelope.size)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        // 校验失败会抛 AEADBadTagException，由调用方转换为"数据损坏"
        return cipher.doFinal(body)
    }

    /** 仅用于"清空并重建"后重新生成密钥（可选能力，默认不调用）。 */
    @Synchronized
    fun deleteKey() {
        if (keyStore.containsAlias(keyAlias)) keyStore.deleteEntry(keyAlias)
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val HEADER_SIZE = 6
        private const val VERSION: Byte = 1

        /** 默认别名带版本号：将来换算法时用新的别名，旧数据走迁移。 */
        const val DEFAULT_ALIAS = "timetable_master_key_v1"

        private val MAGIC = byteArrayOf(0x54, 0x42, 0x4C, 0x31) // "TBL1"
    }
}
