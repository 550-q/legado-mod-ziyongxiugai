package io.legado.app.lib.webdav

import io.legado.app.constant.AppLog
import io.legado.app.utils.defaultSharedPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx

/**
 * WebDAV 请求节流与熔断
 *
 * 坚果云这类服务对 WebDAV 有请求频次限制（免费账号 600 次/30 分钟），
 * 超过后返回 503，并且会在接下来一段时间持续拒绝，失败后连续重试只会把封禁拖得更久。
 *
 * 这里做三件事：
 * 1. 全局串行 + 最小间隔，避免冷启动时几十个请求一起发出去；
 * 2. 30 分钟滑动窗口配额，快用完时主动停，而不是等服务器返回 503；
 * 3. 连续 5xx 或 429 触发熔断，冷却期内直接不发请求；冷却截止时间落盘，
 *    进程被系统杀掉重启后依然生效，不会一重启就再打一遍。
 */
object WebDavThrottle {

    private const val KEY_WINDOW_START = "webDavThrottleWindowStart"
    private const val KEY_WINDOW_COUNT = "webDavThrottleWindowCount"
    private const val KEY_COOLDOWN_UNTIL = "webDavThrottleCooldownUntil"
    private const val KEY_CONSECUTIVE_FAIL = "webDavThrottleConsecutiveFail"

    /** 两次请求之间的最小间隔，避免瞬时并发 */
    private const val MIN_INTERVAL_MS = 120L

    /** 配额统计窗口 */
    private const val WINDOW_MS = 30 * 60 * 1000L

    /** 窗口内允许的请求数，坚果云免费账号是 600，这里留一半余量给备份和其他设备 */
    private const val WINDOW_LIMIT = 300

    /** 冷却时长 */
    private const val COOLDOWN_MS = 20 * 60 * 1000L

    /** 连续多少次服务端错误触发熔断 */
    private const val FAIL_TO_OPEN = 2

    private val mutex = Mutex()
    private var lastRequestAt = 0L

    /** 进程内已发出的 WebDav 请求数，用来给同步轮次打诊断日志 */
    @Volatile
    private var requestCount = 0

    /**
     * 申请一次请求许可
     * @return false 表示冷却中或配额用尽，本次不要发请求
     */
    suspend fun acquire(): Boolean = mutex.withLock {
        val prefs = appCtx.defaultSharedPreferences
        val now = System.currentTimeMillis()
        if (now < prefs.getLong(KEY_COOLDOWN_UNTIL, 0L)) {
            return@withLock false
        }
        var windowStart = prefs.getLong(KEY_WINDOW_START, 0L)
        var windowCount = prefs.getInt(KEY_WINDOW_COUNT, 0)
        if (windowStart <= 0L || now - windowStart >= WINDOW_MS) {
            windowStart = now
            windowCount = 0
        }
        if (windowCount >= WINDOW_LIMIT) {
            return@withLock false
        }
        val waitTime = MIN_INTERVAL_MS - (now - lastRequestAt)
        if (waitTime > 0) {
            delay(waitTime)
        }
        lastRequestAt = System.currentTimeMillis()
        requestCount++
        prefs.edit()
            .putLong(KEY_WINDOW_START, windowStart)
            .putInt(KEY_WINDOW_COUNT, windowCount + 1)
            .apply()
        true
    }

    /**
     * 记录一次响应结果，用于判断是否被服务端限流
     */
    fun onResponse(code: Int) {
        val prefs = appCtx.defaultSharedPreferences
        when {
            code == 429 -> openCooldown("请求过多(429)")
            code >= 500 -> {
                val fail = prefs.getInt(KEY_CONSECUTIVE_FAIL, 0) + 1
                prefs.edit().putInt(KEY_CONSECUTIVE_FAIL, fail).apply()
                if (fail >= FAIL_TO_OPEN) {
                    openCooldown("服务端错误($code)")
                }
            }
            code in 200..399 -> {
                prefs.edit().putInt(KEY_CONSECUTIVE_FAIL, 0).apply()
            }
        }
    }

    private fun openCooldown(reason: String) {
        val prefs = appCtx.defaultSharedPreferences
        val until = System.currentTimeMillis() + COOLDOWN_MS
        prefs.edit()
            .putLong(KEY_COOLDOWN_UNTIL, until)
            .putInt(KEY_CONSECUTIVE_FAIL, 0)
            .apply()
        AppLog.put("WebDav $reason，暂停同步 ${COOLDOWN_MS / 60000} 分钟")
    }

    /** 是否处于熔断冷却期 */
    fun isCooldown(): Boolean {
        return System.currentTimeMillis() <
                appCtx.defaultSharedPreferences.getLong(KEY_COOLDOWN_UNTIL, 0L)
    }

    /** 冷却剩余分钟数，向上取整，没有冷却返回 0 */
    fun cooldownRemainMinutes(): Long {
        val remain = appCtx.defaultSharedPreferences.getLong(KEY_COOLDOWN_UNTIL, 0L) -
                System.currentTimeMillis()
        return if (remain <= 0L) 0L else remain / 60000L + 1L
    }

    /** 进程内已发出的请求总数 */
    fun currentRequestCount(): Int = requestCount

    /** 当前 30 分钟窗口内已用掉的配额 */
    fun currentWindowCount(): Int {
        val prefs = appCtx.defaultSharedPreferences
        val start = prefs.getLong(KEY_WINDOW_START, 0L)
        if (start <= 0L || System.currentTimeMillis() - start >= WINDOW_MS) return 0
        return prefs.getInt(KEY_WINDOW_COUNT, 0)
    }

    /** 用户手动重试 / 重新配置 WebDav 时清空限流状态 */
    fun reset() {
        appCtx.defaultSharedPreferences.edit()
            .remove(KEY_COOLDOWN_UNTIL)
            .putInt(KEY_CONSECUTIVE_FAIL, 0)
            .putLong(KEY_WINDOW_START, 0L)
            .putInt(KEY_WINDOW_COUNT, 0)
            .apply()
    }
}

/** 请求被节流/熔断拦下，上层应该整轮跳过而不是逐条重试 */
class WebDavCooldownException(msg: String) : WebDavException(msg)
