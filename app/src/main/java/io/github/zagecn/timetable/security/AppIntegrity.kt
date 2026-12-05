package io.github.zagecn.timetable.security

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.zagecn.timetable.BuildConfig
import java.security.MessageDigest

/**
 * ============================================================================
 * 自身完整性 / 签名校验 —— 对应审计 R-05
 * ============================================================================
 *
 * 目标不是"防止逆向"（客户端做不到），而是让「重打包后换个渠道发出去的包」在启动时
 * 就能发现自己不是官方包，从而拒绝进入数据界面。
 *
 * 做法：
 *   1. 构建期把发布证书的 SHA-256 写进 BuildConfig.EXPECTED_CERT_SHA256
 *      （来自 gradle.properties 的 timetable.certSha256，可填多个）。
 *   2. 运行期读当前安装包的签名证书，算摘要，逐个比对。
 *   3. 不一致 → 阻断启动（Mismatch）；读不到签名 → 同样阻断（Error）。
 *
 * 边界说明：
 *   · 未配置白名单（NotConfigured）时不阻断，否则会把没配证书的开发包也挡在门外；
 *     发布前必须配置，build.gradle.kts 的 verifyReleaseHardening 会对此告警。
 *   · 这是"自证"，能挡改包重签，但挡不住把校验代码本身 patch 掉的对抗性攻击。
 *     真正的完整性证明要靠服务端策略（Play Integrity 之类），本应用零后端，暂不引入。
 * ============================================================================
 */
object AppIntegrity {

    sealed class Result {
        /** 与白名单一致 */
        object Trusted : Result()

        /** 构建期没有配置白名单（只有开发期会出现） */
        object NotConfigured : Result()

        /** 尚未校验 */
        object Unknown : Result()

        /** 签名与白名单不一致：包被改过或换过签名 */
        data class Mismatch(val actual: String) : Result()

        /** 读不到自身签名（理论上不该发生） */
        data class Error(val detail: String) : Result()
    }

    /** 需要阻断启动的结论 */
    fun isBlocking(result: Result): Boolean =
        result is Result.Mismatch || result is Result.Error

    fun verify(context: Context): Result {
        val expected = expectedDigests()
        if (expected.isEmpty()) return Result.NotConfigured
        val actual = signatureSha256(context) ?: return Result.Error("NO_SIGNATURE")
        return if (expected.any { it.equals(actual, ignoreCase = true) }) {
            Result.Trusted
        } else {
            Result.Mismatch(actual)
        }
    }

    /** 构建期注入的白名单（小写、64 位十六进制） */
    fun expectedDigests(): List<String> =
        BuildConfig.EXPECTED_CERT_SHA256
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.length == 64 }

    /** 当前安装包签名证书的 SHA-256（取第一个签名者，多签场景本应用不支持） */
    fun signatureSha256(context: Context): String? {
        val pm = context.packageManager
        val packageName = context.packageName
        val signatureBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        }
        return signatureBytes?.let { sha256Hex(it) }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }
}
