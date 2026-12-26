package com.dsh.vbz.plugin.pixivic

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate

/**
 * 匿名重建作品详情：虾萌单作品详情接口 `/illusts/{id}` 与搜索接口匿名访问返回 401，
 * 因此用列表上下文（排行日期/页、壁纸类型/页、专题 id）重新拉取列表并找到同一作品。
 * 结果只做短时内存缓存，不写盘、不进备份。
 */
internal class PixivicIllustResolver(
    private val client: PixivicClient,
    private val pageSize: Int,
    private val today: () -> LocalDate,
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val mutex = Mutex()
    private val cache = LinkedHashMap<String, CacheEntry>()

    private data class CacheEntry(
        val illust: PixivicIllust?,
        val expiresAt: Long
    )

    data class RankProbe(
        val date: LocalDate,
        val page: PixivicIllustPage
    )

    /** 从昨天起向前回退最多 [PixivicSite.MAX_DAYS_BACK] 天，找最新有数据的官方排行。 */
    suspend fun latestRankPage(mode: String): RankProbe? {
        var date = today().minusDays(1)
        repeat(PixivicSite.MAX_DAYS_BACK) {
            val page = client.ranks(date, mode, page = 1, pageSize = pageSize)
            if (page.rawWorkCount > 0) return RankProbe(date, page)
            date = date.minusDays(1)
        }
        return null
    }

    suspend fun resolve(remote: PixivicRemote): PixivicIllust? = mutex.withLock {
        val key = remote.cacheKey()
        val now = nowMillis()
        val hit = cache[key]
        if (hit != null && hit.expiresAt > now) return hit.illust
        if (hit != null) cache.remove(key)
        val found = fetch(remote)?.takeIf(PixivicSite::isPubliclyVisible)
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.keys.firstOrNull()?.let(cache::remove)
        }
        cache[key] = CacheEntry(found, nowMillis() + CACHE_TTL_MILLIS)
        found
    }

    suspend fun resolveRemoteId(remoteId: String): PixivicIllust? {
        val remote = PixivicSite.parseRemoteId(remoteId) ?: return null
        return resolve(remote)
    }

    private suspend fun fetch(remote: PixivicRemote): PixivicIllust? = when (remote) {
        is PixivicRemote.Rank -> client.ranks(
            date = remote.date,
            mode = remote.mode,
            page = remote.page,
            pageSize = pageSize
        ).items.firstOrNull { it.id == remote.illustId }

        is PixivicRemote.Wallpaper -> {
            val candidatePages = listOf(remote.page, remote.page - 1, remote.page + 1)
                .distinct()
                .filter { it in 1..PixivicSite.MAX_PAGE }
            var found: PixivicIllust? = null
            for (page in candidatePages) {
                found = client.wallpapers(remote.type, page, pageSize)
                    .items
                    .firstOrNull { it.id == remote.illustId }
                if (found != null) break
            }
            found
        }

        is PixivicRemote.Spotlight -> client.spotlightIllustrations(remote.spotlightId)
            .firstOrNull { it.id == remote.illustId }
    }

    companion object {
        const val CACHE_TTL_MILLIS = 5L * 60L * 1000L
        const val MAX_CACHE_ENTRIES = 64
    }
}
