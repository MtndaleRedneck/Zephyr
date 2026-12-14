package com.bingemote

const val REPO_ISSUES = "https://github.com/MtndaleRedneck/Zephyr/issues"
/** The Zephyr family's own form (BingeMote's is untouched). Entry IDs come from the form's
 *  pre-filled link; the reply-email field (entry.1538046022) is NEVER prefilled. */
const val BUG_FORM_URL = "https://docs.google.com/forms/d/e/1FAIpQLSdzwHtL4OAUFpffzp0WqLq99AfY0QIHrl-CPjFLTp4nL1ThuA/viewform"
private const val ENTRY_MESSAGE = "entry.574867238"
private const val ENTRY_SENT_FROM = "entry.2130527520"
private const val ENTRY_SOURCE = "entry.764416810"
private const val ENTRY_PAIRED = "entry.1337995316"
private const val ENTRY_APP_VERSION = "entry.2049802033"
private const val ENTRY_ANDROID_VERSION = "entry.585666476"
private const val ENTRY_PHONE_MODEL = "entry.1454320634"
private const val ENTRY_DISPLAY = "entry.1450449499"
private const val MAX_ENCODED = 4500

/** The only things a feedback report carries besides what he typed. No PC name, Wi-Fi names, paired phones or file paths. */
data class FeedbackContext(
    val appVersion: String,
    val androidVersion: String,
    val phoneModel: String,
    val display: String = "",
    /** "VLC PC" or "Zephyr PC" - which source was selected when he wrote in. */
    val source: String = "",
    /** e.g. "Zephyr PC paired, VLC PC not paired" - states only, never names or tokens. */
    val paired: String = "",
)

object Feedback {
    /** Trims the text so the encoded link stays well under the roughly 8 KB web servers accept. The preview shows this same trimmed text. */
    fun clean(text: String): String {
        var t = text.trim().take(FEEDBACK_MAX_TEXT)
        while (t.isNotEmpty() && enc(t).length > MAX_ENCODED) t = t.dropLast(50).trimEnd()
        return t
    }

    /** Exactly what is sent, shown before he taps. */
    fun preview(text: String, c: FeedbackContext): String =
        "Message:\n${clean(text).ifEmpty { "(nothing written yet)" }}\n\nSent from: Zephyr Android${contextLines(c)}"

    private fun contextLines(c: FeedbackContext): String {
        var out = ""
        if (c.source.isNotBlank()) out += "\nSource selected: ${c.source}"
        if (c.paired.isNotBlank()) out += "\nPaired: ${c.paired}"
        out += "\nApp version: ${c.appVersion}\nAndroid version: ${c.androidVersion}\nPhone model: ${c.phoneModel}"
        if (c.display.isNotBlank()) out += "\nDisplay: ${c.display}"
        return out
    }

    fun githubUrl(text: String, c: FeedbackContext): String {
        val t = clean(text)
        val title = "Feedback: " + t.lineSequence().firstOrNull().orEmpty().take(60)
        val body = "$t\n\n---\nSent from: Zephyr Android${contextLines(c)}"
        return "$REPO_ISSUES/new?title=${enc(title)}&body=${enc(body)}"
    }

    fun formUrl(text: String, c: FeedbackContext): String =
        "$BUG_FORM_URL?usp=pp_url&$ENTRY_MESSAGE=${enc(clean(text))}&$ENTRY_SENT_FROM=${enc("Zephyr Android")}" +
            "&$ENTRY_SOURCE=${enc(c.source)}&$ENTRY_PAIRED=${enc(c.paired)}&$ENTRY_APP_VERSION=${enc(c.appVersion)}" +
            "&$ENTRY_ANDROID_VERSION=${enc(c.androidVersion)}&$ENTRY_PHONE_MODEL=${enc(c.phoneModel)}&$ENTRY_DISPLAY=${enc(c.display)}"

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    fun context(ctx: android.content.Context) = FeedbackContext(
        BuildConfig.VERSION_NAME,
        "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})",
        listOf(android.os.Build.MANUFACTURER, android.os.Build.MODEL).filter { it.isNotBlank() }.joinToString(" "),
        displayInfo(ctx),
    )

    /** font scale, density and window size - the bits that explain a layout bug. */
    private fun displayInfo(ctx: android.content.Context): String = try {
        val cfg = ctx.resources.configuration
        val dm = ctx.resources.displayMetrics
        val dpiName = when {
            dm.densityDpi <= 240 -> "hdpi"
            dm.densityDpi <= 320 -> "xhdpi"
            dm.densityDpi <= 480 -> "xxhdpi"
            else -> "xxxhdpi"
        }
        "font scale %.2f, %d dpi (%s), screen %dx%d dp".format(
            cfg.fontScale, dm.densityDpi, dpiName, cfg.screenWidthDp, cfg.screenHeightDp)
    } catch (e: Exception) { "" }
}

internal fun feedbackContext(ctx: android.content.Context, remote: RemoteState): FeedbackContext {
    val base = Feedback.context(ctx)
    // Pairing STATES only - never PC names, tokens or addresses.
    val paired = (if (remote.store.zephyrTarget() != null) "Zephyr PC paired" else "Zephyr PC not paired") +
        ", " + (if (remote.store.isConfigured) "VLC PC paired" else "VLC PC not paired")
    return base.copy(
        source = if (remote.store.selectedSource == Source.ZEPHYR) "Zephyr PC" else "VLC PC",
        paired = paired,
    )
}
