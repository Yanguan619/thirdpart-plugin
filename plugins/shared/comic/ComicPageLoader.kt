package com.dsh.vbz.plugin.comic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates in-memory chapter image requests for one reader session.
 *
 * Only the active current-page window keeps requests alive, and at most
 * [maxConcurrentRequests] source calls run at once. Bytes are stored only in
 * [cache]; pending and completed jobs never retain image bytes here.
 */
internal class ComicPageLoader(
    private val source: ComicReaderSource,
    private val cache: ComicPageCache,
    private val scope: CoroutineScope,
    private val maxConcurrentRequests: Int = DEFAULT_MAX_CONCURRENT_REQUESTS,
    private val loadDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onChanged: () -> Unit = {}
) {
    init {
        require(maxConcurrentRequests > 0) {
            "maxConcurrentRequests 必须大于 0"
        }
    }

    private data class Request(
        val chapter: ComicChapter,
        val page: ComicPage,
        val key: ComicPageKey
    )

    private val jobs = LinkedHashMap<ComicPageKey, Job>()
    private val pending = LinkedHashMap<ComicPageKey, Request>()
    private val loading = HashSet<ComicPageKey>()
    private val failures = HashMap<ComicPageKey, String>()
    private var disposed = false
    private var draining = false

    fun bytes(chapter: ComicChapter, page: ComicPage): ByteArray? =
        cache.get(page.cacheKey(chapter))

    fun isLoading(chapter: ComicChapter, page: ComicPage): Boolean =
        page.cacheKey(chapter) in loading

    fun error(chapter: ComicChapter, page: ComicPage): String? =
        failures[page.cacheKey(chapter)]

    fun request(chapter: ComicChapter, page: ComicPage) {
        if (disposed) return
        val key = page.cacheKey(chapter)
        if (cache.get(key) != null || failures.containsKey(key)) return
        if (key in loading || key in jobs || key in pending) return
        enqueue(Request(chapter, page, key))
    }

    /**
     * Keeps requests only for the current page and the planner's adjacent
     * prefetch window. Any older job from a fast scroll is cancelled before
     * new work is queued.
     */
    fun setWindow(
        chapter: ComicChapter,
        pages: List<ComicPage>,
        currentIndex: Int,
        radius: Int = 1,
        maxPrefetchCount: Int = 2
    ) {
        if (disposed) return
        val loadedIndices = pages.indices
            .asSequence()
            .filter { cache.contains(pages[it].cacheKey(chapter)) }
            .toSet()
        val indices = buildList {
            if (currentIndex in pages.indices) add(currentIndex)
            addAll(
                ComicPrefetchPlanner.plan(
                    currentIndex = currentIndex,
                    pageCount = pages.size,
                    loadedIndices = loadedIndices,
                    radius = radius,
                    maxCount = maxPrefetchCount
                )
            )
        }
        val keep = indices.asSequence()
            .map { pages[it].cacheKey(chapter) }
            .toSet()

        var changed = false
        val pendingIterator = pending.entries.iterator()
        while (pendingIterator.hasNext()) {
            if (pendingIterator.next().key !in keep) {
                pendingIterator.remove()
                changed = true
            }
        }
        val jobIterator = jobs.entries.iterator()
        while (jobIterator.hasNext()) {
            val (key, job) = jobIterator.next()
            if (key !in keep) {
                jobIterator.remove()
                loading.remove(key)
                job.cancel()
                changed = true
            }
        }
        if (changed) onChanged()

        indices.forEach { index ->
            request(chapter, pages[index])
        }
    }

    fun retry(chapter: ComicChapter, page: ComicPage) {
        if (disposed) return
        val key = page.cacheKey(chapter)
        if (key in loading || key in jobs || key in pending) return
        cache.remove(key)
        failures.remove(key)
        onChanged()
        enqueue(Request(chapter, page, key))
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        pending.clear()
        loading.clear()
        failures.clear()
    }

    private fun enqueue(request: Request) {
        pending[request.key] = request
        drainPending()
    }

    private fun drainPending() {
        if (disposed || draining) return
        draining = true
        try {
            while (!disposed && jobs.size < maxConcurrentRequests) {
                val next = pending.entries.firstOrNull() ?: break
                pending.remove(next.key)
                start(next.value)
            }
        } finally {
            draining = false
        }
    }

    private fun start(request: Request) {
        loading += request.key
        onChanged()
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val bytes = withContext(loadDispatcher) {
                    source.loadPageImage(request.page)
                }
                if (bytes.isEmpty()) {
                    throw ComicReaderException("图片内容为空，请稍后重试。")
                }
                if (!disposed && jobs[request.key] === job) {
                    cache.put(request.key, bytes)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!disposed && jobs[request.key] === job) {
                    failures[request.key] =
                        ComicErrorMapper.message(error, "图片加载失败，请稍后重试")
                }
            } finally {
                if (jobs[request.key] === job) {
                    jobs.remove(request.key)
                    loading.remove(request.key)
                    onChanged()
                }
                drainPending()
            }
        }
        jobs[request.key] = job
        job.start()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_REQUESTS = 3
    }
}
