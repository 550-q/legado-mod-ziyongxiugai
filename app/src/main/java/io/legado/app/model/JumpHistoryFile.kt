package io.legado.app.model

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.help.book.BookHelp
import java.io.File

/**
 * 每本书自己的跳转记录文件，放在本书缓存目录下：book_cache/<书>/jump_history.json。
 *
 * 朗读时点「后台」回书架、或直接打开另一本书时，本书还没处理的跳转记录靠这个文件保留，
 * 每本书各存一份、互不干扰；下次打开本书、返回书架弹出「恢复阅读位置」并点「退出」时才删除。
 */
object JumpHistoryFile {

    private const val FILE_NAME = "jump_history.json"
    private const val MAX_COUNT = 30

    private val gson = Gson()
    private val lock = Any()

    fun fileOf(book: Book): File {
        return File(File(BookHelp.cachePath, book.getFolderName()), FILE_NAME)
    }

    fun load(book: Book): List<ReadJumpRecord> {
        synchronized(lock) {
            val file = fileOf(book)
            if (!file.exists() || file.length() == 0L) return emptyList()
            return runCatching {
                val raw = file.readText(Charsets.UTF_8)
                gson.fromJson<Array<ReadJumpRecord>>(
                    raw,
                    object : TypeToken<Array<ReadJumpRecord>>() {}.type
                )?.toList().orEmpty()
            }.onFailure {
                AppLog.put("读取跳转记录出错\n${it.localizedMessage}", it)
            }.getOrDefault(emptyList())
        }
    }

    fun save(book: Book, records: List<ReadJumpRecord>) {
        synchronized(lock) {
            val file = fileOf(book)
            if (records.isEmpty()) {
                file.delete()
                return
            }
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(
                    gson.toJson(records.take(MAX_COUNT)),
                    Charsets.UTF_8
                )
            }.onFailure {
                AppLog.put("保存跳转记录出错\n${it.localizedMessage}", it)
            }
        }
    }

    fun delete(book: Book) {
        synchronized(lock) {
            runCatching {
                fileOf(book).delete()
            }
        }
    }
}
