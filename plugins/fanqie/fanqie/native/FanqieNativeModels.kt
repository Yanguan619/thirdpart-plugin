package com.dsh.vbz.plugin.fanqie.native

data class FanqieNativeSearchItem(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val intro: String,
    val status: String,
    val tags: List<String>
)

data class FanqieNativeSearchPage(
    val items: List<FanqieNativeSearchItem>,
    val nextOffset: String? = null
)

data class FanqieNativeDetail(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val intro: String,
    val status: String,
    val tags: List<String>
)

data class FanqieNativeCategory(
    val id: String,
    val name: String,
    val group: String? = null
)

data class FanqieNativeChapter(
    val id: String,
    val title: String,
    val locked: Boolean,
    val lockReason: String? = null
)

data class FanqieMangaPage(
    val index: Int,
    val url: String,
    val keyHex: String? = null
)

data class FanqieAudioStream(
    val url: String,
    val keyHex: String?,
    val durationSeconds: Double? = null
)

data class FanqieVideoStream(
    val url: String,
    val keyHex: String?,
    val encrypted: Boolean
)

/** 业务上不可原生播放/阅读的内容（锁定、付费、加密流等），不得伪装成功。 */
class FanqieMediaProtectedException(message: String) : Exception(message)
