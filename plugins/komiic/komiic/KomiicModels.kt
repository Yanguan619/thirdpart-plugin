package com.dsh.vbz.plugin.komiic

data class KomiicWork(
    val id: String,
    val title: String,
    val status: String? = null,
    val year: Int? = null,
    val coverUrl: String? = null,
    val authors: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val description: String = "",
    val contentType: String
)

data class KomiicChapter(
    val id: String,
    val serial: String,
    val type: String,
    val size: Int,
    val publishedAt: String? = null
)

data class KomiicWorkPage(
    val items: List<KomiicWork>,
    val hasNext: Boolean
)

data class KomiicImageTicket(
    val url: String,
    val ticket: String,
    val kid: String,
    val width: Int,
    val height: Int,
    val expiresAt: String
)

enum class KomiicFailureKind {
    AUTH_REQUIRED,
    BLOCKED,
    QUOTA,
    RATE_LIMIT,
    NOT_FOUND,
    PARSE,
    NETWORK,
    UNKNOWN
}

class KomiicException(
    message: String,
    val kind: KomiicFailureKind,
    val httpStatus: Int? = null,
    cause: Throwable? = null
) : Exception(message, cause)
