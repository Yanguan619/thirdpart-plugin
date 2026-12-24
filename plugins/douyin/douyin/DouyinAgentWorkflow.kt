package com.dsh.vbz.plugin.douyin

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class DouyinWorkflowStage {
    Covers,
    Selecting,
    Downloading,
    Packaging,
    WritingShelf,
    Done,
}

data class DouyinWorkflowProgress(
    val stage: DouyinWorkflowStage,
    val done: Int,
    val total: Int,
    val detail: String? = null,
)

data class DouyinWorkflowResult(
    val selectedIndices: List<Int>,
    val selectedCount: Int,
    val deliveredFiles: Int,
    val folderName: String?,
    val folderUri: String?,
    val chapters: Int,
    val videos: Int,
)

/**
 * 抖音应用内 Agent 工作流：封面下载 → 视觉模型筛选 → 媒体下载 → CBZ/VBZ 打包 → SAF 写入书架。
 * 抓取由 [DouyinProfileScraper] 在官方 WebView 中完成，这里只消费已落盘的采集结果。
 */
class DouyinAgentWorkflow(
    context: Context,
    private val transport: DouyinHttpTransport = OkHttpDouyinTransport(),
    private val sleep: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    private val appContext = context.applicationContext
    private val coverService = DouyinCoverService(transport, sleep)
    private val selectionClient = DouyinSelectionClient(transport, sleep)
    private val mediaDownloader = DouyinMediaDownloader(transport, sleep)
    private val packager = DouyinPackager()
    private val libraryWriter = DouyinLibraryWriter(appContext)

    suspend fun process(
        scrape: DouyinScrapeResult,
        config: DouyinProviderConfig,
        targetTreeUri: String?,
        onProgress: (DouyinWorkflowProgress) -> Unit = {},
    ): DouyinWorkflowResult = withContext(Dispatchers.IO) {
        val accountDir = File(scrape.accountDir)
        val posts = scrape.posts
        if (posts.isEmpty()) throw DouyinMediaException("no posts available")

        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Covers, 0, posts.size))
        val covers = coverService.downloadAll(accountDir, posts) { done, total ->
            onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Covers, done, total))
        }

        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Selecting, 0, posts.size))
        val selection = selectionClient.select(
            posts = posts,
            coverDataUrl = { idx ->
                val file = covers[idx]?.file
                    ?: throw DouyinSelectionException("missing cover for work #$idx")
                DouyinImageEncoder.encodeDataUrl(file.readBytes(), 768)
            },
            config = config,
            onProgress = { progress ->
                onProgress(
                    DouyinWorkflowProgress(
                        stage = DouyinWorkflowStage.Selecting,
                        done = progress.processed,
                        total = progress.total,
                        detail = progress.selected.toString(),
                    )
                )
            },
        )
        DouyinAccountStore.writeSelection(accountDir, selection)
        if (selection.selectedIndices.isEmpty()) {
            onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Done, 0, 0))
            return@withContext DouyinWorkflowResult(
                selectedIndices = emptyList(),
                selectedCount = 0,
                deliveredFiles = 0,
                folderName = null,
                folderUri = null,
                chapters = 0,
                videos = 0,
            )
        }
        if (targetTreeUri.isNullOrBlank()) {
            throw DouyinDeliveryException("shelf folder not authorized")
        }

        val selected = selection.selectedIndices
        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Downloading, 0, selected.size))
        val downloaded = mediaDownloader.downloadSelected(accountDir, posts, selected) { done, total ->
            onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Downloading, done, total))
        }

        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Packaging, 0, downloaded.size))
        val nickname = scrape.meta.nickname?.takeIf { it.isNotBlank() } ?: "account"
        val packaged = packager.packageSelected(
            accountDir = accountDir,
            nickname = nickname,
            douyinId = scrape.meta.douyinId,
            works = downloaded,
            covers = covers,
        ) { done, total ->
            onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Packaging, done, total))
        }

        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.WritingShelf, 0, packaged.chapters.size + packaged.vbzFiles.size))
        val delivery = libraryWriter.deliver(
            treeUri = targetTreeUri,
            nickname = nickname,
            packaged = packaged,
        )
        onProgress(DouyinWorkflowProgress(DouyinWorkflowStage.Done, delivery.writtenFiles, delivery.writtenFiles))
        DouyinWorkflowResult(
            selectedIndices = selected,
            selectedCount = selected.size,
            deliveredFiles = delivery.writtenFiles,
            folderName = delivery.folderName,
            folderUri = delivery.folderUri,
            chapters = packaged.chapters.size,
            videos = packaged.vbzFiles.size,
        )
    }
}
