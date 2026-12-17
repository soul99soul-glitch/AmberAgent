package app.amber.feature.macgateway

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.service.notification.StatusBarNotification
import app.amber.feature.system.AmberNotificationListenerService
import java.text.Normalizer

internal const val LISTENER_ACCESS_SETTING = "enabled_notification_listeners"

internal fun Context.canReadInsightNotifications(): Boolean = runCatching {
    val component = ComponentName(this, AmberNotificationListenerService::class.java)
    if (Build.VERSION.SDK_INT >= 27) {
        getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(component) == true
    } else {
        Settings.Secure.getString(contentResolver, LISTENER_ACCESS_SETTING)
            ?.split(':')?.any { ComponentName.unflattenFromString(it) == component } == true
    }
}.getOrDefault(false)

/** Only the filtered projection survives the listener callback. */
internal object NotificationInsightFilter {
    private val sources = Regex(
        """bank|payment|wallet|alipay|unionpay|paypal|authenticat|authy|password|passwd|bitwarden|keepass|lastpass|passkey|passbolt|protonpass|duomobile|dashlane|agilebits|microsoft.msa.auth|(?:^|[.])(?:pay|gpay|otp|totp|mfa|2fa|aegis|andotp|icbc|ccb|boc|cmb|cmbchina|abchina|spdb|ecitic|tenpay|googleauth)(?:[.]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val excludedCategories = setOf("sys", "service", "progress", "status", "transport", "auth", "payment", "finance", "otp")
    private val hidden = Regex(
        """隐藏(?:了)?(?:通知|内容|消息|预览)|不显示(?:通知|内容|消息|预览)|敏感内容|隐私保护|隐私通知|私密通知|(?:内容|预览|通知|消息)(?:已|被)?隐藏|解锁(?:后)?(?:查看|显示)|新消息|新通知|(?:content|preview|notification|message) (?:is )?hidden|hidden (?:content|preview)|unlock to (?:view|see|read)|^(?:new message|new notification)$""",
        RegexOption.IGNORE_CASE,
    )
    private val sensitive = Regex(
        """验证码|校验码|动态码|安全码|认证码|短信码|登录码|一次性|口令|密码|密钥|私钥|令牌|银行|支付|转账|汇款|收款|付款|余额|卡号|证件号|身份证|护照|证件号码|登录.{0,8}(?:确认|请求|验证|授权)|(?:确认|验证|授权|允许).{0,8}登录|(?<![a-z])[tm]?otp(?![a-z])|pass(?:code|word)|verification.?code|security.?code|one.?time|2fa|authenticat|log.?in|sign.?in|payment|transfer|balance|bank|card.?number|passport|identity.?number|id.?number|credit.?card|api.?key|private.?key|secret|token|bearer|\bpin\b|(?<!\p{Nd})\p{Nd}{4,8}(?!\p{Nd})|\p{Nd}{12,}|(?:\p{Nd}[ -]?){15,18}[xX]?""",
        RegexOption.IGNORE_CASE,
    )
    private val spaces = Regex("""[\p{Z}\p{Cc}\p{Cf}]+""")
    private val phone = Regex("""\+?\p{Nd}(?:[ ()-]*\p{Nd}){8,}""")
    private val email = Regex("""[\p{L}\p{N}._%+-]+@[\p{L}\p{N}.-]+""")
    private val link = Regex("""((?:[a-zA-Z][\w+.-]*://|www\.|[\w.-]+\.[a-zA-Z]{2,})[^\s?#]*)[?#][^\s]*""")

    private fun normalize(value: String) =
        value.replace(spaces, " ").trim()

    private fun redact(value: String, limit: Int): String {
        val withoutQuery = if ('?' in value || '#' in value) value.replace(link, "$1") else value
        val withoutEmail = if ('@' in withoutQuery) withoutQuery.replace(email, "[邮箱]") else withoutQuery
        val masked = withoutEmail.replace(phone, "[电话]")
        return masked.substring(0, masked.offsetByCodePoints(0, minOf(limit, masked.codePointCount(0, masked.length))))
    }

    // NotificationCompat also calls setProgress(0, 0, false) on ordinary posts.
    // Exclude progress by category and persistent flags without inspecting any extra content.
    internal fun eligible(flags: Int, visibility: Int, category: String?): Boolean {
        val blocked = Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_GROUP_SUMMARY
        return flags and blocked == 0 && visibility != Notification.VISIBILITY_SECRET &&
            category?.lowercase() !in excludedCategories
    }

    fun fromPosted(sbn: StatusBarNotification, applicationId: String): NotificationInsight? {
        val notification = sbn.notification
        if (sbn.isOngoing || !eligible(notification.flags, notification.visibility, notification.category)) return null
        return filter(
            applicationId, sbn.packageName, sbn.key, sbn.postTime,
            notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
        )
    }

    fun filter(
        applicationId: String, packageName: String, key: String, postedAtMs: Long, title: String, text: String,
    ): NotificationInsight? {
        if (packageName.length !in 1..150 || packageName.isBlank() || key.isBlank() || postedAtMs < 0 ||
            packageName == applicationId || packageName == "app.amber.agent" || packageName.startsWith("app.amber.agent.") ||
            packageName == "android" || packageName == "com.android.systemui" || sources.containsMatchIn(packageName)
        ) return null
        val heading = normalize(title)
        val body = normalize(text)
        val combined = Normalizer.normalize("$heading $body".trim(), Normalizer.Form.NFKC)
        if (combined.isEmpty() || hidden.containsMatchIn(heading) || hidden.containsMatchIn(body) ||
            sensitive.containsMatchIn(combined) || sensitive.containsMatchIn(combined.replace(" ", ""))
        ) return null
        val safeTitle = redact(heading, 48)
        val safeText = redact(body, 160)
        val id = PeerDirectCrypto.sha256Hex("$packageName\n$key\n$safeTitle\n$safeText".toByteArray())
        return NotificationInsight(id, packageName, postedAtMs, safeTitle, safeText)
    }
}

/** Owned by a single pairing, accessed under the reporter's session lock. */
internal class NotificationInsightCollector {
    private val items = mutableMapOf<String, NotificationInsight>()
    var changedAt: Long? = null
        private set

    fun replace(key: String, item: NotificationInsight?, now: Long, elapsed: Long) {
        expire(now, elapsed)
        val slot = PeerDirectCrypto.sha256Hex(key.toByteArray())
        val prior = items[slot]
        if (prior != null && item != null && (prior.id == item.id || prior.postedAtMs > item.postedAtMs)) return
        if (items.remove(slot) != null) changedAt = changedAt ?: elapsed
        if (item == null || !valid(item, now)) return
        val duplicate = items.entries.firstOrNull { (_, other) ->
            other.packageName == item.packageName && other.title == item.title && other.text == item.text &&
                kotlin.math.abs(other.postedAtMs - item.postedAtMs) < 600_000L
        }
        if (duplicate != null) {
            if (duplicate.value.postedAtMs >= item.postedAtMs) return
            items.remove(duplicate.key)
        }
        items[slot] = item
        if (items.size > 20) items.remove(items.minBy { it.value.postedAtMs }.key)
        changedAt = changedAt ?: elapsed
    }

    val nextExpiryMs: Long?
        get() = items.values.minOfOrNull { it.postedAtMs + 21_600_000L }

    private fun valid(item: NotificationInsight, now: Long) = item.postedAtMs in (now - 21_600_000L + 1)..(now + 300_000L)

    fun expire(now: Long, elapsed: Long) {
        if (items.values.removeAll { !valid(it, now) }) changedAt = changedAt ?: elapsed
    }

    fun resend(elapsed: Long) {
        if (items.isNotEmpty()) changedAt = changedAt ?: elapsed
    }

    fun batch(base: DeviceContextSnapshotUpload): List<NotificationInsight> {
        val sorted = items.values.sortedByDescending { it.postedAtMs }.toMutableList()
        while (sorted.isNotEmpty() && MacGatewayWireJson.encodeToString(
                DeviceContextSnapshotUpload.serializer(), base.copy(notificationBatch = sorted),
            ).toByteArray().size > 32_768
        ) {
            items.values.remove(sorted.removeAt(sorted.lastIndex))
        }
        return sorted
    }

    fun acknowledge(sent: List<NotificationInsight>) {
        if (sent.size == items.size && items.values.containsAll(sent)) changedAt = null
    }
}

/** No initial snapshot: only posts delivered after opt-in are eligible. */
interface InsightNotificationSource {
    fun granted(): Boolean
    fun listen(posted: (String, NotificationInsight?) -> Unit): () -> Unit
}

internal class AndroidInsightNotificationSource(private val context: Context) : InsightNotificationSource {
    override fun granted() = context.canReadInsightNotifications()

    override fun listen(posted: (String, NotificationInsight?) -> Unit): () -> Unit {
        val listener = object : AmberNotificationListenerService.Listener {
            override fun onNotificationPosted(sbn: StatusBarNotification) {
                // The shared listener logs escaping exceptions, including malformed remote extras.
                runCatching {
                    if (granted()) posted(sbn.key, NotificationInsightFilter.fromPosted(sbn, context.packageName))
                }
            }
        }
        AmberNotificationListenerService.addListener(listener)
        return { AmberNotificationListenerService.removeListener(listener) }
    }
}
