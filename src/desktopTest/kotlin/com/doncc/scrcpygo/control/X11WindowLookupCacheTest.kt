package com.doncc.scrcpygo.control

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class X11WindowLookupCacheTest {

    @Test
    fun cachedWindowIdHitsWithoutScanningOtherWindows() {
        val cache = X11WindowLookupCache()
        val titles = mapOf(
            101L to "Browser",
            202L to "Pixel (ABC123)",
            303L to "Terminal"
        )
        val stack = listOf(101L, 202L, 303L)

        // 首次查找命中并写入缓存
        val firstMatch = cache.findInClientList("ABC123", stack) { id ->
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "ABC123") } == true
        }
        assertEquals(202L, firstMatch)
        assertEquals(202L, cache.getCachedId("ABC123"))

        // 第二次查找只应校验缓存的 202L，不再遍历其他窗口
        val probedIds = mutableListOf<Long>()
        val secondMatch = cache.findInClientList("ABC123", stack) { id ->
            probedIds.add(id)
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "ABC123") } == true
        }
        assertEquals(202L, secondMatch)
        assertEquals(listOf(202L), probedIds)
    }

    @Test
    fun invalidatedCacheFallsBackToReverseStackScanAndFindsRecreatedWindow() {
        val cache = X11WindowLookupCache()
        cache.remember("ABC123", 202L)

        val titles = mapOf(
            101L to "Browser",
            404L to "Pixel (ABC123)",
            505L to "Editor"
        )
        val probedIds = mutableListOf<Long>()
        val match = cache.findInClientList("ABC123", listOf(101L, 404L, 505L)) { id ->
            probedIds.add(id)
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "ABC123") } == true
        }

        assertEquals(404L, match)
        assertEquals(404L, cache.getCachedId("ABC123"))
        // 从 Z 轴顶部倒序扫描：先查 505L，再命中 404L 后立即停止，不查 101L
        assertEquals(listOf(505L, 404L), probedIds)
    }

    @Test
    fun mismatchedTitleOnReusedWindowIdInvalidatesCache() {
        val cache = X11WindowLookupCache()
        cache.remember("ABC123", 202L)

        val titles = mapOf(
            202L to "Unrelated App",
            303L to "Other App"
        )
        val match = cache.findInClientList("ABC123", listOf(202L, 303L)) { id ->
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "ABC123") } == true
        }

        assertNull(match)
        assertNull(cache.getCachedId("ABC123"))
    }

    @Test
    fun multipleDevicesKeepIndependentCachedWindowIds() {
        val cache = X11WindowLookupCache()
        val titles = mapOf(
            10L to "3588A (10.40.4.125:5555)",
            20L to "3588A (10.40.5.134:1100)"
        )
        val stack = listOf(10L, 20L)

        val first = cache.findInClientList("10.40.4.125:5555", stack) { id ->
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "10.40.4.125:5555") } == true
        }
        val second = cache.findInClientList("10.40.5.134:1100", stack) { id ->
            titles[id]?.let { ControlPadRules.matchesScrcpyWindowTitle(it, "10.40.5.134:1100") } == true
        }

        assertEquals(10L, first)
        assertEquals(20L, second)
        assertEquals(10L, cache.getCachedId("10.40.4.125:5555"))
        assertEquals(20L, cache.getCachedId("10.40.5.134:1100"))
    }

    @Test
    fun recursiveFallbackIsThrottledPerSerial() {
        val cache = X11WindowLookupCache(recursiveFallbackIntervalMs = 2_000L)

        assertTrue(cache.shouldAllowRecursiveFallback("DEV1", 10_000L))
        assertFalse(cache.shouldAllowRecursiveFallback("DEV1", 10_500L))
        assertFalse(cache.shouldAllowRecursiveFallback("DEV1", 11_999L))
        assertTrue(cache.shouldAllowRecursiveFallback("DEV1", 12_000L))
        // 其他设备互不干扰
        assertTrue(cache.shouldAllowRecursiveFallback("DEV2", 10_500L))
    }
}
