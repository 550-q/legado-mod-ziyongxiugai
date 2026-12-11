package io.legado.app.help

import android.net.Uri
import io.legado.app.R
import io.legado.app.constant.AppLog
import io.legado.app.constant.PreferKey
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookProgress
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.config.AppConfig
import io.legado.app.help.storage.Backup
import io.legado.app.help.storage.Restore
import io.legado.app.lib.webdav.Authorization
import io.legado.app.lib.webdav.ObjectNotFoundException
import io.legado.app.lib.webdav.WebDav
import io.legado.app.lib.webdav.WebDavCooldownException
import io.legado.app.lib.webdav.WebDavException
import io.legado.app.lib.webdav.WebDavFile
import io.legado.app.lib.webdav.WebDavThrottle
import io.legado.app.model.remote.RemoteBookWebDav
import io.legado.app.utils.AlphanumComparator
import io.legado.app.utils.FileUtils
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.UrlUtil
import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.defaultSharedPreferences
import io.legado.app.utils.fromJsonObject
import io.legado.app.utils.getPrefString
import io.legado.app.utils.isJson
import io.legado.app.utils.normalizeFileName
import io.legado.app.utils.removePref
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import splitties.init.appCtx
import java.io.File

/**
 * webDav初始化会访问网络,不要放到主线程
 */
object AppWebDav {
    private const val defaultWebDavUrl = "https://dav.jianguoyun.com/dav/"
    private val bookProgressUrl get() = "${rootWebDavUrl}bookProgress/"
    private val exportsWebDavUrl get() = "${rootWebDavUrl}books/"
    private val bgWebDavUrl get() = "${rootWebDavUrl}background/"

    var authorization: Authorization? = null
        private set

    var defaultBookWebDav: RemoteBookWebDav? = null

    val isOk get() = authorization != null

    val isJianGuoYun get() = rootWebDavUrl.startsWith(defaultWebDavUrl, true)

    init {
        runBlocking {
            upConfig()
        }
    }

    private val rootWebDavUrl: String
        get() {
            val configUrl = appCtx.getPrefString(PreferKey.webDavUrl)?.trim()
            var url = if (configUrl.isNullOrEmpty()) defaultWebDavUrl else configUrl
            if (!url.endsWith("/")) url = "${url}/"
            AppConfig.webDavDir?.trim()?.let {
                if (it.isNotEmpty()) {
                    url = "${url}${it}/"
                }
            }
            return url
        }

    suspend fun upConfig() {
        kotlin.runCatching {
            authorization = null
            defaultBookWebDav = null
            val account = appCtx.getPrefString(PreferKey.webDavAccount)
            val password = appCtx.getPrefString(PreferKey.webDavPassword)
            if (!account.isNullOrEmpty() && !password.isNullOrEmpty()) {
                val mAuthorization = Authorization(account, password)
                checkAuthorization(mAuthorization)
                WebDav(rootWebDavUrl, mAuthorization).makeAsDir()
                WebDav(bookProgressUrl, mAuthorization).makeAsDir()
                WebDav(exportsWebDavUrl, mAuthorization).makeAsDir()
                WebDav(bgWebDavUrl, mAuthorization).makeAsDir()
                val rootBooksUrl = "${rootWebDavUrl}books/"
                defaultBookWebDav = RemoteBookWebDav(rootBooksUrl, mAuthorization)
                authorization = mAuthorization
            }
        }
    }

    @Throws(WebDavException::class)
    private suspend fun checkAuthorization(authorization: Authorization) {
        if (!WebDav(rootWebDavUrl, authorization).check()) {
            appCtx.removePref(PreferKey.webDavPassword)
            appCtx.toastOnUi(R.string.webdav_application_authorization_error)
            throw WebDavException(appCtx.getString(R.string.webdav_application_authorization_error))
        }
    }

    @Throws(Exception::class)
    suspend fun getBackupNames(): ArrayList<String> {
        val names = arrayListOf<String>()
        authorization?.let {
            var files = WebDav(rootWebDavUrl, it).listFiles()
            files = files.sortedWith { o1, o2 ->
                AlphanumComparator.compare(o1.displayName, o2.displayName)
            }.reversed()
            files.forEach { webDav ->
                val name = webDav.displayName
                if (name.startsWith("backup")) {
                    names.add(name)
                }
            }
        } ?: throw NoStackTraceException("webDav没有配置")
        return names
    }

    @Throws(WebDavException::class)
    suspend fun restoreWebDav(name: String) {
        authorization?.let {
            val webDav = WebDav(rootWebDavUrl + name, it)
            webDav.downloadTo(Backup.zipFilePath, true)
            FileUtils.delete(Backup.backupPath)
            ZipUtils.unZipToPath(File(Backup.zipFilePath), Backup.backupPath)
            Restore.restoreLocked(Backup.backupPath)
        }
    }

    suspend fun hasBackUp(backUpName: String): Boolean {
        authorization?.let {
            val url = "$rootWebDavUrl${backUpName}"
            return WebDav(url, it).exists()
        }
        return false
    }

    suspend fun lastBackUp(): Result<WebDavFile?> {
        return kotlin.runCatching {
            authorization?.let {
                var lastBackupFile: WebDavFile? = null
                WebDav(rootWebDavUrl, it).listFiles().reversed().forEach { webDavFile ->
                    if (webDavFile.displayName.startsWith("backup")) {
                        if (lastBackupFile == null
                            || webDavFile.lastModify > lastBackupFile.lastModify
                        ) {
                            lastBackupFile = webDavFile
                        }
                    }
                }
                lastBackupFile
            }
        }
    }

    /**
     * webDav备份
     * @param fileName 备份文件名
     */
    @Throws(Exception::class)
    suspend fun backUpWebDav(fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        authorization?.let {
            val putUrl = "$rootWebDavUrl$fileName"
            WebDav(putUrl, it).upload(Backup.zipFilePath)
        }
    }

    /**
     * 获取云端所有背景名称
     */
    private suspend fun getAllBgWebDavFiles(): Result<List<WebDavFile>> {
        return kotlin.runCatching {
            if (!NetworkUtils.isAvailable())
                throw NoStackTraceException("网络未连接")
            authorization.let {
                it ?: throw NoStackTraceException("webDav未配置")
                WebDav(bgWebDavUrl, it).listFiles()
            }
        }
    }

    /**
     * 上传背景图片
     */
    suspend fun upBgs(files: Array<File>) {
        val authorization = authorization ?: return
        if (!NetworkUtils.isAvailable()) return
        val bgWebDavFiles = getAllBgWebDavFiles().getOrThrow()
            .map { it.displayName }
            .toSet()
        files.forEach {
            if (!bgWebDavFiles.contains(it.name) && it.exists()) {
                WebDav("$bgWebDavUrl${it.name}", authorization)
                    .upload(it)
            }
        }
    }

    /**
     * 下载背景图片
     */
    suspend fun downBgs() {
        val authorization = authorization ?: return
        if (!NetworkUtils.isAvailable()) return
        val bgWebDavFiles = getAllBgWebDavFiles().getOrThrow()
            .map { it.displayName }
            .toSet()
    }

    @Suppress("unused")
    suspend fun exportWebDav(byteArray: ByteArray, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = exportsWebDavUrl + fileName
                WebDav(putUrl, it).upload(byteArray, "text/plain")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

    suspend fun exportWebDav(uri: Uri, fileName: String) {
        if (!NetworkUtils.isAvailable()) return
        try {
            authorization?.let {
                // 如果导出的本地文件存在,开始上传
                val putUrl = exportsWebDavUrl + fileName
                WebDav(putUrl, it).upload(uri, "text/plain")
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            AppLog.put("WebDav导出失败\n${e.localizedMessage}", e, true)
        }
    }

    /* ---------------- 阅读进度同步：限流 / 增量 / 熔断 ---------------- */

    private const val KEY_PROGRESS_MTIME_INDEX = "webDavProgressMtimeIndex"

    /** 云端各进度文件的最后修改时间，用来判断远端有没有变化，避免每次启动都全量 GET */
    private var progressMtimeIndex: HashMap<String, Long>? = null

    /** 本进程内最近一次成功上传的进度指纹，进度没变过就不再重复上传 */
    private val uploadedFingerprints = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun progressIndex(): HashMap<String, Long> {
        progressMtimeIndex?.let { return it }
        val map = kotlin.runCatching {
            GSON.fromJsonObject<HashMap<String, Long>>(
                appCtx.defaultSharedPreferences.getString(KEY_PROGRESS_MTIME_INDEX, null)
            ).getOrNull()
        }.getOrNull() ?: hashMapOf()
        progressMtimeIndex = map
        return map
    }

    private fun saveProgressIndex() {
        val map = progressMtimeIndex ?: return
        appCtx.defaultSharedPreferences.edit()
            .putString(KEY_PROGRESS_MTIME_INDEX, GSON.toJson(map))
            .apply()
    }

    private fun progressFingerprint(book: Book): String {
        return "${book.durChapterIndex}:${book.durChapterPos}"
    }

    /**
     * 启动后的进度同步
     * 延后触发：冷启动时先让 WebDav 初始化、界面起来，也避开"刚被系统杀掉又被拉起"的瞬间
     */
    suspend fun startupSync(delayMillis: Long = 8_000) {
        if (!AppConfig.syncBookProgress) return
        delay(delayMillis)
        if (!NetworkUtils.isAvailable()) return
        downloadAllBookProgress()
    }

    suspend fun uploadBookProgress(
        book: Book,
        toast: Boolean = false,
        onSuccess: (() -> Unit)? = null
    ) {
        val authorization = authorization ?: return
        if (!AppConfig.syncBookProgress) return
        if (!NetworkUtils.isAvailable()) return
        if (WebDavThrottle.isCooldown()) {
            if (toast) appCtx.toastOnUi(R.string.webdav_sync_paused)
            return
        }
        val fileName = getProgressFileName(book.name, book.author)
        val fingerprint = progressFingerprint(book)
        if (uploadedFingerprints[fileName] == fingerprint) {
            //进度没变，不必重复上传（原来每次退出阅读页都会 PUT 一次）
            onSuccess?.invoke()
            return
        }
        try {
            val bookProgress = BookProgress(book)
            val json = GSON.toJson(bookProgress)
            val url = getProgressUrl(book.name, book.author)
            WebDav(url, authorization).upload(json.toByteArray(), "application/json")
            book.syncTime = System.currentTimeMillis()
            uploadedFingerprints[fileName] = fingerprint
            onSuccess?.invoke()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is WebDavCooldownException) {
                if (toast) appCtx.toastOnUi(R.string.webdav_sync_paused)
                return
            }
            AppLog.put("上传进度失败\n${e.localizedMessage}", e, toast)
        }
    }

    suspend fun uploadBookProgress(bookProgress: BookProgress, onSuccess: (() -> Unit)? = null) {
        try {
            val authorization = authorization ?: return
            if (!AppConfig.syncBookProgress) return
            if (!NetworkUtils.isAvailable()) return
            if (WebDavThrottle.isCooldown()) return
            val fileName = getProgressFileName(bookProgress.name, bookProgress.author)
            val fingerprint = "${bookProgress.durChapterIndex}:${bookProgress.durChapterPos}"
            if (uploadedFingerprints[fileName] == fingerprint) {
                onSuccess?.invoke()
                return
            }
            val json = GSON.toJson(bookProgress)
            val url = getProgressUrl(bookProgress.name, bookProgress.author)
            WebDav(url, authorization).upload(json.toByteArray(), "application/json")
            uploadedFingerprints[fileName] = fingerprint
            onSuccess?.invoke()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is WebDavCooldownException) return
            AppLog.put("上传进度失败\n${e.localizedMessage}", e)
        }
    }

    private fun getProgressUrl(name: String, author: String): String {
        return bookProgressUrl + getProgressFileName(name, author)
    }

    private fun getProgressFileName(name: String, author: String): String {
        return UrlUtil.replaceReservedChar("${name}_${author}".normalizeFileName()) + ".json"
    }

    /**
     * 获取书籍进度
     * @param quiet 批量同步时置 true，单本失败不再逐条写日志，由批量调用汇总
     * @param onNotFound 云端没有这本书的进度文件（404）时回调，便于调用方按「跳过」处理
     */
    suspend fun getBookProgress(
        book: Book,
        quiet: Boolean = false,
        onNotFound: (() -> Unit)? = null
    ): BookProgress? {
        val url = getProgressUrl(book.name, book.author)
        kotlin.runCatching {
            val authorization = authorization ?: return null
            WebDav(url, authorization).download().let { byteArray ->
                val json = String(byteArray)
                if (json.isJson()) {
                    return GSON.fromJsonObject<BookProgress>(json).getOrNull()
                }
            }
        }.onFailure {
            currentCoroutineContext().ensureActive()
            if (it is ObjectNotFoundException) {
                onNotFound?.invoke()
                if (onNotFound == null && !quiet) {
                    AppLog.put("获取书籍进度失败\n${it.localizedMessage}", it)
                }
            } else if (!quiet && it !is WebDavCooldownException) {
                AppLog.put("获取书籍进度失败\n${it.localizedMessage}", it)
            }
        }
        return null
    }

    /**
     * 拉取所有书籍的云端进度
     * 先用一次 PROPFIND 拿到目录清单，再按"远端改动时间"做增量：
     * 只有远端文件变化过的书才会 GET，不会每次启动都把几十本书全拉一遍。
     */
    suspend fun downloadAllBookProgress() {
        val authorization = authorization ?: return
        if (!NetworkUtils.isAvailable()) return
        if (WebDavThrottle.isCooldown()) {
            AppLog.put("WebDav 限流冷却中，本轮跳过同步（剩余约 ${WebDavThrottle.cooldownRemainMinutes()} 分钟）")
            return
        }
        val bookProgressFiles = kotlin.runCatching {
            WebDav(bookProgressUrl, authorization).listFiles()
        }.getOrElse { e ->
            currentCoroutineContext().ensureActive()
            if (e !is WebDavCooldownException) {
                AppLog.put("获取进度列表失败\n${e.localizedMessage}", e)
            }
            return
        }
        val remoteFiles = hashMapOf<String, WebDavFile>()
        bookProgressFiles.forEach {
            remoteFiles[it.displayName] = it
        }
        val index = progressIndex()
        val startRequestCount = WebDavThrottle.currentRequestCount()
        var downloaded = 0
        var skipped = 0
        var failed = 0
        var interrupted = false
        for (book in appDb.bookDao.all) {
            val progressFileName = getProgressFileName(book.name, book.author)
            val webDavFile = remoteFiles[progressFileName] ?: continue
            if (webDavFile.lastModify > 0 && index[progressFileName] == webDavFile.lastModify) {
                //远端文件和上次处理时一模一样，跳过
                skipped++
                continue
            }
            if (webDavFile.lastModify <= book.syncTime) {
                //本地同步时间大于上传时间不用同步
                if (webDavFile.lastModify > 0) index[progressFileName] = webDavFile.lastModify
                skipped++
                continue
            }
            var progressNotExist = false
            val bookProgress = getBookProgress(book, quiet = true) { progressNotExist = true }
            if (bookProgress == null) {
                if (progressNotExist) {
                    //云端没有这本书的进度文件（列表里的残留项），不算失败
                    skipped++
                    continue
                }
                failed++
                //已经触发熔断就没必要继续把后面的书挨个试一遍
                if (WebDavThrottle.isCooldown()) {
                    interrupted = true
                    break
                }
                continue
            }
            if (webDavFile.lastModify > 0) index[progressFileName] = webDavFile.lastModify
            downloaded++
            if (bookProgress.durChapterIndex > book.durChapterIndex
                || (bookProgress.durChapterIndex == book.durChapterIndex
                        && bookProgress.durChapterPos > book.durChapterPos)
            ) {
                book.durChapterIndex = bookProgress.durChapterIndex
                book.durChapterPos = bookProgress.durChapterPos
                book.durChapterTitle = bookProgress.durChapterTitle
                book.durChapterTime = bookProgress.durChapterTime
                book.syncTime = System.currentTimeMillis()
                appDb.bookDao.update(book)
            }
        }
        saveProgressIndex()
        val usedRequest = WebDavThrottle.currentRequestCount() - startRequestCount
        AppLog.put(
            "阅读进度同步：更新 $downloaded 本，跳过 $skipped 本，失败 $failed 本，" +
                    "本轮请求 $usedRequest 次，30分钟窗口已用 ${WebDavThrottle.currentWindowCount()}" +
                    if (interrupted) "，已触发限流冷却，本轮中止" else ""
        )
    }

}
