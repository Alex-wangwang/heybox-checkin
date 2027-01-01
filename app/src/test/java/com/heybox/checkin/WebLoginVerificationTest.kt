package com.heybox.checkin

import com.heybox.checkin.ui.awaitWebLoginVerification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WebLoginVerificationTest {
    @Test
    fun `返回解析结果也保留未确认的空结果`() = runBlocking {
        assertEquals("account", awaitWebLoginVerification(this) { "account" })
        assertEquals(null, awaitWebLoginVerification<String?>(this) { null })
    }

    @Test
    fun `解析异常交给调用方处理且不取消页面`() = runBlocking {
        val failure = IllegalStateException("parse failed")
        try {
            awaitWebLoginVerification<Unit>(this) { throw failure }
            fail("应该返回解析异常")
        } catch (e: IllegalStateException) {
            // 协程栈恢复可能复制异常并将原异常放到 cause，不能要求引用相同。
            assertEquals(failure.javaClass, e.javaClass)
            assertEquals(failure.message, e.message)
            assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === failure })
        }
        assertTrue(currentCoroutineContext().isActive)
        assertEquals("retry", awaitWebLoginVerification(this) { "retry" })
    }

    @Test
    fun `同步调用仍阻塞时等待方也能超时退出`() = runBlocking {
        val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        try {
            val waiter = async {
                try {
                    awaitWebLoginVerification(requestScope, timeoutMillis = 1_000L) {
                        started.complete(Unit)
                        try {
                            release.await()
                            "late account"
                        } finally {
                            stopped.countDown()
                        }
                    }
                    false
                } catch (e: TimeoutCancellationException) {
                    true
                }
            }
            withTimeout(5_000L) { started.await() }
            assertTrue(withTimeout(5_000L) { waiter.await() })
            assertEquals(1L, stopped.count)
        } finally {
            release.countDown()
            requestScope.cancel()
            assertTrue(withContext(Dispatchers.IO) { stopped.await(5L, TimeUnit.SECONDS) })
        }
    }

    @Test
    fun `页面取消时取消解析且不交付成功`() = runBlocking {
        val requestScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        var delivered = false
        try {
            val waiter = launch {
                awaitWebLoginVerification<Unit>(requestScope) {
                    try {
                        started.complete(Unit)
                        awaitCancellation()
                    } finally {
                        stopped.complete(Unit)
                    }
                }
                delivered = true
            }
            withTimeout(5_000L) { started.await() }
            waiter.cancelAndJoin()
            withTimeout(5_000L) { stopped.await() }
            assertTrue(waiter.isCancelled)
            assertFalse(delivered)
        } finally {
            requestScope.cancel()
        }
    }

    @Test
    fun `解析主动取消时保留取消语义`() = runBlocking {
        try {
            awaitWebLoginVerification<Unit>(this) { throw CancellationException("closed") }
            fail("应该抛出取消异常")
        } catch (e: CancellationException) {
            assertEquals("closed", e.message)
        }
        assertTrue(currentCoroutineContext().isActive)
    }
}
