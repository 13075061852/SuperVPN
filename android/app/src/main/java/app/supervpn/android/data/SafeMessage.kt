package app.supervpn.android.data

// Some Android log transports strip ESC and leave the numeric color codes behind.
private val colorCode = Regex("""(?:\u001B?\[|\u009B)[0-9;]{0,40}m""")
private val link = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")
private val secrets = Regex("""(?i)["']?(?:password|passwd|token|authorization|uuid|private[_-]?key|secret)["']?\s*[=:：].*""")
private val uuid = Regex("""(?i)\b[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\b""")

/** User-visible diagnostics may originate in parsers, native libraries or remote servers. */
fun safeMessage(text: String): String {
    val redacted = link.replace(colorCode.replace(text, ""), "[链接已隐藏]")
    return uuid.replace(secrets.replace(redacted, "[凭据已隐藏]"), "[标识已隐藏]")
}
