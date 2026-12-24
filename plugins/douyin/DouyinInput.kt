package com.dsh.vbz.plugin

object DouyinInput {
    private const val URL_CHARS = "A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%"
    private val urlRegex = Regex("https?://[$URL_CHARS]+")
    private val bareUrlRegex = Regex(
        "(?:(?:v|www)\\.douyin\\.com|www\\.iesdouyin\\.com)/[$URL_CHARS]+",
        RegexOption.IGNORE_CASE
    )
    private val secUidRegex = Regex("MS4w[A-Za-z0-9_-]+")
    private val trailingChars = ".,;:!?)]}，。；：！？）】》」』"

    fun normalize(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return text
        urlRegex.find(text)?.value?.trimEnd { it in trailingChars }?.let { return it }
        bareUrlRegex.find(text)?.value?.trimEnd { it in trailingChars }?.let {
            return "https://$it"
        }
        secUidRegex.find(text)?.value?.let { return it }
        return text
    }
}
