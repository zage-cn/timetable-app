package io.github.zagecn.timetable.data

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * ============================================================================
 * 口令加密（用于"加密导出"，对应审计 R-06）
 * ============================================================================
 *
 * 与 [CryptoBox] 的分工：
 *   CryptoBox       密钥在设备 Android Keystore 里，只保护"本机数据"，换机即解不开；
 *   PortableCrypto  密钥由用户口令派生，导出的文件可以带走、可以发给别人，
 *                   只要对方知道口令就能还原。
 *
 * 算法：PBKDF2-HMAC-SHA256（默认 12 万次）派生 256 位密钥 + AES-256-GCM。
 * 每次导出都重新生成 salt 与 IV，两者随密文一起存，不需要保密，但不能复用。
 *
 * 信封格式（大端）：
 * ```
 * 0..3    magic "TBLP"
 * 4       version = 1
 * 5..8    iterations (Int)
 * 9..24   salt (16 字节)
 * 25..36  iv (12 字节)
 * 37..    ciphertext + 16 字节 GCM tag
 * ```
 * ============================================================================
 */
object PortableCrypto {

    /** 口令最短位数。6 位只防"随手一导"，真要防爆破得靠长口令 + 高迭代 */
    const val MIN_PASSWORD_LENGTH = 6

    /** PBKDF2 迭代次数：手机上大约 0.1–0.3 秒，兼顾体验与离线爆破成本 */
    const val DEFAULT_ITERATIONS = 120_000

    private const val VERSION: Byte = 1
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 12
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private const val HEADER_SIZE = 4 + 1 + 4 + SALT_SIZE + IV_SIZE

    private val MAGIC = byteArrayOf(0x54, 0x42, 0x4C, 0x50) // "TBLP"
    private val random = SecureRandom()

    fun encrypt(
        plain: ByteArray,
        password: CharArray,
        iterations: Int = DEFAULT_ITERATIONS
    ): ByteArray {
        require(password.size >= MIN_PASSWORD_LENGTH) { "口令至少 $MIN_PASSWORD_LENGTH 位" }

        val salt = ByteArray(SALT_SIZE).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(password, salt, iterations))
        val iv = cipher.iv
        require(iv.size == IV_SIZE) { "GCM IV 长度异常：${iv.size}" }
        val body = cipher.doFinal(plain)

        val buffer = ByteBuffer.allocate(HEADER_SIZE + body.size)
        buffer.put(MAGIC)
        buffer.put(VERSION)
        buffer.putInt(iterations)
        buffer.put(salt)
        buffer.put(iv)
        buffer.put(body)
        return buffer.array()
    }

    fun decrypt(envelope: ByteArray, password: CharArray): ByteArray {
        require(envelope.size > HEADER_SIZE + TAG_BITS / 8) { "密文长度异常" }

        val buffer = ByteBuffer.wrap(envelope)
        val magic = ByteArray(MAGIC.size).also { buffer.get(it) }
        require(magic.contentEquals(MAGIC)) { "不是本应用导出的加密文件" }
        val version = buffer.get()
        require(version == VERSION) { "不支持的加密文件版本：$version" }
        val iterations = buffer.int
        require(iterations in 10_000..1_000_000) { "PBKDF2 迭代次数异常" }
        val salt = ByteArray(SALT_SIZE).also { buffer.get(it) }
        val iv = ByteArray(IV_SIZE).also { buffer.get(it) }
        val body = ByteArray(buffer.remaining()).also { buffer.get(it) }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(password, salt, iterations),
            GCMParameterSpec(TAG_BITS, iv)
        )
        // 口令错或文件被改都会抛 AEADBadTagException，由调用方转成"口令错误/文件损坏"
        return cipher.doFinal(body)
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        return try {
            SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    private const val TRANSFORMATION = "AES/GCM/NoPadding"
}
