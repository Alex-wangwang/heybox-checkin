package com.heybox.checkin.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout

/**
 * 页面可以在等待超时后恢复操作，不必等同步 HTTP 调用自行结束。
 * 解析任务仍归页面 scope 管理；退出等待时取消，迟到的结果不会交付给界面。
 */
internal suspend fun <T> awaitWebLoginVerification(
    scope: CoroutineScope,
    timeoutMillis: Long = 30_000L,
    resolve: suspend () -> T,
): T {
    val pending = scope.async(Dispatchers.IO) {
        try {
            Result.success(resolve())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 在等待方处理失败，避免解析任务先取消整个页面的 scope。
            Result.failure<T>(e)
        }
    }
    return try {
        withTimeout(timeoutMillis) { pending.await().getOrThrow() }
    } finally {
        pending.cancel()
    }
}
