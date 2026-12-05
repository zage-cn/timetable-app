package com.local.courseweb

import android.content.Context
import android.content.SharedPreferences
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection

/**
 * ============================================================================
 * 证书固定（TOFU：Trust On First Use）—— 对应审计 R-02
 * ============================================================================
 *
 * 审计结论是「未实施证书固定，系统信任区被污染即可解密教务流量」。教务入口域名由
 * 用户输入（决策 D1），所以静态 pin 不可行，这里用首次使用即信任：
 *
 *   第 1 次访问某 host：与系统信任链握手 → 记录叶证书公钥（SPKI）的 SHA-256
 *   之后每次访问：重新取证书指纹比对
 *     · 一致 → 放行
 *     · 不一致 → 判定 Mismatch：阻断加载/导入，清会话，弹窗说明
 *               （学校换证属于正常情况，用户可显式「更新指纹」后继续）
 *     · 探测失败 → 不算失败（校方可能拒绝 HEAD），放行但记一条日志，
 *                  TLS 本身仍由系统信任库校验，不会因此变成明文
 *
 * 为什么用 SPKI 而不是整张证书：整张证书有有效期，续期就变；SPKI 在"同一把私钥
 * 重新签发"时保持不变，误报少得多。换密钥（真正需要警惕的场景）仍然会变。
 *
 * 探测请求的约束：
 *   · 只对 host 根路径发一个 HEAD，不带任何 Cookie / 身份信息 / 业务参数
 *   · 8 秒超时，失败即放行（不阻断正常使用）
 *   · 走 HttpsURLConnection 默认信任链 → 同样受 network_security_config 约束，
 *     用户自装证书不被信任，这一点与 WebView 保持一致
 * ============================================================================
 */

/** 一次证书探测的结果：只保留展示与比对需要的最小字段。 */
data class HostCertInfo(
    val host: String,
    val subject: String,
    val issuer: String,
    val spkiSha256: String,
    val notAfterMs: Long
) {
    /** 展示用颁发者：优先取 CN，没有就截断整串（避免弹窗里塞一长串 RDN） */
    fun issuerName(): String {
        val cn = issuer.split(',')
            .map { it.trim() }
            .firstOrNull { it.startsWith("CN=", ignoreCase = true) }
        return cn?.substringAfter('=')?.takeIf { it.isNotBlank() } ?: issuer.take(48)
    }

    /** 展示用指纹前缀，形如 3A:1F:...（只在诊断界面用，不进日志） */
    fun fingerprintShort(): String =
        spkiSha256.chunked(2).take(8).joinToString(":").uppercase()
}

/** 一次指纹校验的结论。 */
sealed class PinVerdict {
    /** 首次见到这个 host，指纹已记录 */
    data class FirstUse(val info: HostCertInfo) : PinVerdict()

    /** 与记录一致 */
    data class Matched(val info: HostCertInfo) : PinVerdict()

    /** 与记录不一致：必须阻断，等用户确认 */
    data class Mismatch(val info: HostCertInfo, val pinnedSpki: String) : PinVerdict()

    /** 未做校验（关闭固定 / 探测失败 / 域名非法），调用方按"放行"处理 */
    data class Skipped(val reason: String, val info: HostCertInfo? = null) : PinVerdict()
}

/**
 * 证书探测。只做 TLS 握手取证书，不解析、不保存响应体。
 */
object HostCertProbe {

    private const val TIMEOUT_MS = 8_000

    fun probe(host: String?): HostCertInfo? {
        val normalized = DomainWhitelist.normalizeHost(host) ?: return null
        val conn: HttpsURLConnection = try {
            (URL("https://$normalized/").openConnection() as HttpsURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "HEAD"
                useCaches = false
                // 明确的、可识别的 UA：学校侧如看到这条请求，能知道是客户端在做证书探测
                setRequestProperty("User-Agent", "TimetableCertProbe/1.0")
            }
        } catch (t: Throwable) {
            return null
        }
        return try {
            try {
                conn.connect()
            } catch (t: Throwable) {
                // 握手成功后 HTTP 层报错（405/403 等）不影响取证书；
                // 真正握手失败（证书不被系统信任）时下面拿不到证书，返回 null
            }
            val leaf = conn.serverCertificates
                ?.filterIsInstance<X509Certificate>()
                ?.firstOrNull()
                ?: return null
            HostCertInfo(
                host = normalized,
                subject = leaf.subjectX500Principal.name,
                issuer = leaf.issuerX500Principal.name,
                spkiSha256 = spkiSha256(leaf),
                notAfterMs = leaf.notAfter.time
            )
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /** SubjectPublicKeyInfo 的 SHA-256，64 位小写十六进制 */
    fun spkiSha256(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 0x10) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }
}

/**
 * 指纹存储。放在独立 SharedPreferences 里，跟 school_entry / 课表密文分开：
 * 前两者属于"用户数据"，指纹属于"信任决策"，混在一起会让"清除课表"意外丢掉信任记录。
 */
class CertPinStore(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun pinnedSpki(host: String): String? = prefs.getString(keySpki(host), null)

    fun pinnedIssuer(host: String): String? = prefs.getString(keyIssuer(host), null)

    fun pinnedAt(host: String): Long = prefs.getLong(keyAt(host), 0L)

    fun pin(info: HostCertInfo) {
        prefs.edit()
            .putString(keySpki(info.host), info.spkiSha256)
            .putString(keyIssuer(info.host), info.issuerName())
            .putLong(keyAt(info.host), System.currentTimeMillis())
            .apply()
    }

    fun forget(host: String) {
        prefs.edit()
            .remove(keySpki(host))
            .remove(keyIssuer(host))
            .remove(keyAt(host))
            .apply()
    }

    fun clearAll() {
        prefs.edit().clear().apply()
    }

    private fun keySpki(host: String) = "$PREFIX_SPKI$host"
    private fun keyIssuer(host: String) = "$PREFIX_ISSUER$host"
    private fun keyAt(host: String) = "$PREFIX_AT$host"

    private companion object {
        const val PREFS_NAME = "cert_pins"
        const val PREFIX_SPKI = "spki_"
        const val PREFIX_ISSUER = "issuer_"
        const val PREFIX_AT = "pinned_at_"
    }
}

/**
 * TOFU 校验器。**阻塞式**，必须在工作线程调用（CourseWebView 用单线程池调用它）。
 */
class TofuPinVerifier(context: Context, private val enabled: Boolean) {

    private val store = CertPinStore(context)

    fun isEnabled(): Boolean = enabled

    fun pinnedIssuer(host: String?): String? {
        val h = DomainWhitelist.normalizeHost(host) ?: return null
        return store.pinnedIssuer(h)
    }

    fun pinnedAt(host: String?): Long {
        val h = DomainWhitelist.normalizeHost(host) ?: return 0L
        return store.pinnedAt(h)
    }

    fun verify(host: String?): PinVerdict {
        val h = DomainWhitelist.normalizeHost(host) ?: return PinVerdict.Skipped("BAD_HOST")
        if (!enabled) return PinVerdict.Skipped("PIN_DISABLED")

        val info = HostCertProbe.probe(h) ?: return PinVerdict.Skipped("PROBE_FAILED")
        val pinned = store.pinnedSpki(h)
        return when {
            pinned.isNullOrBlank() -> {
                store.pin(info)
                PinVerdict.FirstUse(info)
            }

            info.spkiSha256.equals(pinned, ignoreCase = true) -> PinVerdict.Matched(info)

            else -> PinVerdict.Mismatch(info, pinned)
        }
    }

    /** 用户确认"是学校换证"后调用：用新指纹覆盖旧记录 */
    fun trust(info: HostCertInfo) = store.pin(info)

    fun forget(host: String?) {
        val h = DomainWhitelist.normalizeHost(host) ?: return
        store.forget(h)
    }

    fun clearAll() = store.clearAll()
}
