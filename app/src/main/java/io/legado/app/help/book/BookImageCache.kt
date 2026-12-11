package io.legado.app.help.book

import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.model.ImageProvider
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一次性缓存本书所有章节的图片
 *
 * 阅读页只在打开章节时按需缓存图片，导出 EPUB 时只会打包已经缓存到
 * `book_cache/<书>/images` 里的图片，所以图片多的书要逐章打开才能导出完整。
 * 这里按章扫描正文里的 img 标签，把图片全部下载到同一目录，导出时即可直接使用。
 */
object BookImageCache {

    /** 同时下载的图片数量，太大会被图源限流 */
    private const val CONCURRENCY = 3

    data class Progress(
        val chapterDone: Int = 0,
        val chapterCount: Int = 0,
        val cached: Int = 0,
        val existed: Int = 0,
        val failed: Int = 0,
        /** 没有本地正文的章节数（在线书没缓存正文时会跳过） */
        val noContentChapter: Int = 0,
        val finished: Boolean = false
    ) {
        val imageTotal: Int get() = cached + existed + failed
    }

    suspend fun cacheAllImages(
        book: Book,
        onProgress: (Progress) -> Unit = {}
    ): Progress = withContext(IO) {
        val chapters = appDb.bookChapterDao
            .getChapterList(book.bookUrl)
            .filter { !it.isVolume }
        val bookSource = appDb.bookSourceDao.getBookSource(book.origin)
        val contentProcessor = ContentProcessor.get(book)
        val chapterCount = chapters.size
        val cached = AtomicInteger()
        val existed = AtomicInteger()
        val failed = AtomicInteger()
        var noContentChapter = 0
        var chapterDone = 0
        val handledSrcs = HashSet<String>()
        val semaphore = Semaphore(CONCURRENCY)

        fun currentProgress(finished: Boolean = false) = Progress(
            chapterDone = chapterDone,
            chapterCount = chapterCount,
            cached = cached.get(),
            existed = existed.get(),
            failed = failed.get(),
            noContentChapter = noContentChapter,
            finished = finished
        )

        for (chapter in chapters) {
            ensureActive()
            val content = runCatching { BookHelp.getContent(book, chapter) }
                .onFailure {
                    AppLog.put("缓存图片：读取正文失败 ${book.name} ${chapter.title}", it)
                }
                .getOrNull()
            // 与阅读页、导出走同一套替换处理，保证图片地址和导出时一致
            val displayContent = content?.let {
                runCatching {
                    contentProcessor.getContent(book, chapter, it, includeTitle = false).toString()
                }.getOrDefault(it)
            }
            if (displayContent == null || displayContent.isEmpty()) {
                noContentChapter++
            } else {
                val srcs = runCatching {
                    BookHelp.flowImages(chapter, displayContent).toList()
                }.getOrDefault(emptyList())
                    .filter { handledSrcs.add(it) }
                if (srcs.isNotEmpty()) {
                    coroutineScope {
                        srcs.forEach { src ->
                            launch {
                                semaphore.withPermit {
                                    ensureActive()
                                    if (BookHelp.isImageExist(book, src)) {
                                        existed.incrementAndGet()
                                    } else {
                                        runCatching {
                                            ImageProvider.cacheImage(book, src, bookSource)
                                        }.onSuccess {
                                            if (BookHelp.isImageExist(book, src)) {
                                                cached.incrementAndGet()
                                            } else {
                                                failed.incrementAndGet()
                                            }
                                        }.onFailure {
                                            failed.incrementAndGet()
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            chapterDone++
            onProgress(currentProgress())
        }
        currentProgress(finished = true).also { onProgress(it) }
    }
}
