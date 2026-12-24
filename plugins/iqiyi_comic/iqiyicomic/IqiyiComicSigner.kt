package com.dsh.vbz.plugin.iqiyicomic

import kotlin.random.Random
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.security.MessageDigest

/** 爱奇艺漫画 H5 公开接口路径（来自 Mihon 扩展与当前生效的 H5 页面）。 */
object IqiyiComicApiPaths {
    const val SEARCH = "/views/1.0/search"
    const val POPULAR = "/views/1.0/classify/popularity_list"
    const val DETAIL = "/views/1.0/comicDetail"
    const val CATALOG = "/views/comicCatalog"
    const val READ = "/read/pcw/1.0/read"
}

data class IqiyiSignedRequest(
    val url: HttpUrl,
    val sign: String
)

/**
 * 爱奇艺漫画公开 H5 请求签名。
 *
 * 与 Mihon `iqiyi__Iqiyi.kt` 和 H5 前端一致：
 * - query 顺序：业务参数 -> qiyiId -> timeStamp -> srcPlatform -> appVer
 *   -> agentVersion -> agentType；
 * - 签名输入：`encodedPath + encodedQuery + 公开 appKey` 的 MD5 小写十六进制；
 * - qiyiId 是随机 32 位十六进制设备标识，不含账号信息；timeStamp 为毫秒。
 *
 * 这里的 appKey 是公开 H5 前端常量，不是登录/账号密钥；请求不带 Cookie。
 */
object IqiyiComicSigner {
    private const val HEX = "0123456789abcdef"

    fun randomQiyiId(random: Random = Random.Default): String = buildString(32) {
        repeat(32) { append(HEX[random.nextInt(HEX.length)]) }
    }

    fun signedRequest(
        path: String,
        params: List<Pair<String, String>>,
        qiyiId: String,
        timeStamp: Long
    ): IqiyiSignedRequest {
        val builder = "https://${IqiyiComicSite.API_HOST}".toHttpUrl().newBuilder()
            .encodedPath(path)
        params.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        builder
            .addQueryParameter("qiyiId", qiyiId)
            .addQueryParameter("timeStamp", timeStamp.toString())
            .addQueryParameter("srcPlatform", IqiyiComicSite.SRC_PLATFORM)
            .addQueryParameter("appVer", IqiyiComicSite.APP_VER)
            .addQueryParameter("agentVersion", IqiyiComicSite.AGENT_VERSION)
            .addQueryParameter("agentType", IqiyiComicSite.AGENT_TYPE)
        val url = builder.build()
        val sign = md5Hex(url.encodedPath + url.encodedQuery + IqiyiComicSite.API_KEY)
        return IqiyiSignedRequest(url = url, sign = sign)
    }

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            digest.forEach { byte ->
                val value = byte.toInt() and 0xFF
                append(HEX[value ushr 4])
                append(HEX[value and 0x0F])
            }
        }
    }
}
