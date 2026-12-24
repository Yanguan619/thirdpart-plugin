package com.dsh.vbz.plugin

/**
 * 咚漫插件的可读中文错误文案。
 *
 * 网络/HTTP/章节/图片的错误映射集中在这里，单测不访问网络即可覆盖。
 */
object DongmanErrors {
    const val NETWORK = "连接咚漫失败，请检查网络后重试。"
    const val READ_FAILED = "读取咚漫响应失败，请稍后重试。"
    const val EMPTY_PAGE = "咚漫返回了空页面，请稍后重试。"
    const val EMPTY_CHAPTER_PAGE = "章节页返回了空页面，请稍后重试。"
    const val INVALID_CHAPTER_URL = "章节链接无效，请返回目录后重试。"
    const val INVALID_WORK_ID = "作品编号无效，请返回搜索重试。"
    const val UNREADABLE_CHAPTER = "章节页没有可读图片，请稍后重试，或在应用内官网查看。"
    const val NON_OFFICIAL_IMAGE = "章节图片地址不在咚漫官方域名内，已停止加载。"
    const val NON_OFFICIAL_REDIRECT = "咚漫页面跳转到了非官方站点，已停止加载。"
    const val IMAGE_EMPTY = "图片内容为空，请稍后重试。"
    const val IMAGE_TOO_LARGE = "图片文件过大，已停止加载。"
    const val IMAGE_NETWORK = "图片加载失败，请检查网络后重试。"
    const val IMAGE_READ_FAILED = "图片读取失败，请检查网络后重试。"
    const val PARTIAL_CATALOG = "部分目录加载失败，已显示已读取的章节；可在应用内官网作品页查看完整目录。"
    const val LONG_CATALOG = "公开目录较长，已显示前 %d 页（%d 话）；更多章节请在应用内官网作品页查看。"

    /** 章节页被站点重定向回作品目录页：匿名态下不可读（需要登录/咚币解锁/未上架）。 */
    const val LOCKED_REDIRECT = "本章在匿名状态下不可读，可能需要登录或咚币解锁；请在本页返回目录，并在应用内官网查看。"
    const val LOCKED_PAGE = "本章需要登录或咚币解锁后阅读；请在应用内官网完成登录/购买。"
    const val LOCKED_CATALOG = "本章需要登录或咚币解锁后阅读；请点击下方按钮在应用内官网完成登录/购买。"
    const val LOCKED_WAIT_FREE = "本章需等待免费或登录后阅读；请在应用内官网查看。"

    fun httpMessage(code: Int, chapter: Boolean = false): String = when {
        code == 403 -> "咚漫拒绝访问（HTTP 403），可能触发访问限制；请稍后重试，或改用应用内官网查看。"
        code == 404 && chapter -> "章节不存在或已下架（HTTP 404），请返回目录重试。"
        code == 404 -> "咚漫页面不存在（HTTP 404），请稍后重试。"
        code == 429 -> "咚漫请求过于频繁（HTTP 429），请稍后重试，不要连续刷新。"
        code in 500..599 -> "咚漫服务暂时不可用（HTTP $code），请稍后重试。"
        code in 400..499 -> "咚漫返回异常请求状态（HTTP $code），请稍后重试。"
        else -> "咚漫返回异常状态（HTTP $code），请稍后重试。"
    }

    fun imageHttpMessage(code: Int): String = when (code) {
        403 -> "图片访问被拒绝（HTTP 403），可能已失效或需要登录；请在应用内官网查看。"
        429 -> "图片请求过于频繁（HTTP 429），请稍后重试。"
        in 300..399 -> "图片请求被重定向（HTTP $code），已停止加载。"
        in 500..599 -> "图片服务暂时不可用（HTTP $code），请稍后重试。"
        else -> "图片加载失败（HTTP $code），请稍后重试。"
    }
}
