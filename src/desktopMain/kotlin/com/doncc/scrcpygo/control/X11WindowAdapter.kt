package com.doncc.scrcpygo.control

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.platform.unix.X11
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.NativeLongByReference
import com.sun.jna.ptr.PointerByReference
import java.awt.Window

/**
 * 投屏窗口句柄缓存与查找策略（纯逻辑，便于单元测试）。
 *
 * 1. 优先校验上次命中的窗口 ID 是否仍在当前活跃客户窗口列表中，命中则零遍历直接返回；
 * 2. 缓存失效时，倒序扫描活跃客户窗口列表（优先检查 Z 轴靠前的窗口）；
 * 3. 若活跃列表未命中，按节流间隔决定是否允许回退到完整窗口树递归，防止窗口未出现时每 100ms 反复全树扫描。
 */
internal class X11WindowLookupCache(
    private val recursiveFallbackIntervalMs: Long = 2_000L
) {
    private val cachedIds = HashMap<String, Long>()
    private val lastFallbackAtMs = HashMap<String, Long>()

    fun getCachedId(serial: String): Long? = cachedIds[serial]

    fun remember(serial: String, windowId: Long) {
        cachedIds[serial] = windowId
    }

    fun invalidate(serial: String) {
        cachedIds.remove(serial)
    }

    fun clear() {
        cachedIds.clear()
        lastFallbackAtMs.clear()
    }

    /**
     * 基于当前平铺客户窗口列表，按优先级查找匹配指定序列号的窗口 ID。
     */
    fun findInClientList(
        serial: String,
        clientList: List<Long>,
        matchesWindow: (Long) -> Boolean
    ): Long? {
        val cachedId = cachedIds[serial]
        if (cachedId != null) {
            if (clientList.contains(cachedId) && matchesWindow(cachedId)) {
                return cachedId
            }
            cachedIds.remove(serial)
        }

        // 从 Z 轴顶部往底部扫描，新弹出或前台投屏窗口通常更快命中
        for (index in clientList.indices.reversed()) {
            val windowId = clientList[index]
            if (windowId == cachedId) continue
            if (matchesWindow(windowId)) {
                cachedIds[serial] = windowId
                return windowId
            }
        }
        return null
    }

    /**
     * 判断当前时刻是否允许回退到整棵窗口树递归查找。
     */
    fun shouldAllowRecursiveFallback(serial: String, nowMs: Long): Boolean {
        val last = lastFallbackAtMs[serial]
        if (last != null && nowMs - last < recursiveFallbackIntervalMs) {
            return false
        }
        lastFallbackAtMs[serial] = nowMs
        return true
    }
}

/**
 * Linux X11 平台窗口定位与 Z 轴层级同步适配器。
 *
 * 采用“瞬态父窗口关系（WM_TRANSIENT_FOR）+ EWMH 堆叠校准（_NET_RESTACK_WINDOW）”组合策略：
 * - 优先建立非模态瞬态父窗口关系，让主流窗口管理器原生维持控制条紧贴在投屏窗口上方；
 * - 同时校验根窗口的 _NET_CLIENT_LIST_STACKING 与 _NET_WM_STATE_ABOVE，必要时发消息精准校准；
 * - 点击控制条激活时，若投屏窗口被压在下面，发送重排消息将其联动抬起至控制条正下方。
 *
 * 性能与内存说明：
 * - 所有对外入口通过对象互斥锁串行访问内部长连接会话（X11Session），复用 Display、Atom 缓存和
 *   JNA 输出参数缓冲区，避免 100ms 轮询持续制造大量短命 com.sun.jna.Memory / CleanerRef 对象；
 * - 查找窗口时优先通过 _NET_CLIENT_LIST_STACKING + 窗口句柄缓存完成定位，避免频繁递归整棵窗口树。
 */
internal object X11WindowAdapter : PlatformWindowAdapter {
    /** ICCCM 定义的最小化（Iconic）状态值，WM_STATE 属性为 3 时表示窗口已最小化。 */
    private const val ICONIC_STATE = 3L

    /** EWMH source indication = 2（分页器/窗口控制工具发起），窗口管理器更倾向受理重排请求。 */
    private const val EWMH_SOURCE_PAGER = 2L

    /** _NET_WM_STATE 操作码：移除 / 添加 */
    private const val NET_WM_STATE_REMOVE = 0L
    private const val NET_WM_STATE_ADD = 1L

    /** 是否启用 WM_TRANSIENT_FOR 绑定；若实测特定桌面环境限制了坐标移动，可一键退回纯堆叠重排。 */
    private const val USE_TRANSIENT_FOR_HINT = true

    private val lookupCache = X11WindowLookupCache()
    private var session: X11Session? = null

    init {
        Runtime.getRuntime().addShutdownHook(Thread {
            closeSession()
        })
    }

    /**
     * 持有复用的 X11 长连接、Atom 缓存与 JNA 临时输出缓冲区。
     * 仅在 X11WindowAdapter 的同步锁内使用，不存在多线程并发竞争。
     */
    private class X11Session(
        val display: X11.Display,
        val root: X11.Window
    ) {
        val atomCache = HashMap<String, X11.Atom?>()

        // 复用的 JNA 输出参数引用，避免每次轮询反复 malloc + 注册 JNA CleanerRef
        val actualType = X11.AtomByReference()
        val actualFormat = IntByReference()
        val itemCount = NativeLongByReference()
        val bytesAfter = NativeLongByReference()
        val propertyPtr = PointerByReference()

        val rootReturn = X11.WindowByReference()
        val parentReturn = X11.WindowByReference()
        val childrenPtr = PointerByReference()
        val childCount = IntByReference()

        val coordX = IntByReference()
        val coordY = IntByReference()
        val coordChild = X11.WindowByReference()
        val namePtr = PointerByReference()

        val windowAttributes = X11.XWindowAttributes()
        val outerAttributes = X11.XWindowAttributes()
        val transientBuffer = Memory(Native.LONG_SIZE.toLong())

        fun internAtom(name: String): X11.Atom? {
            if (atomCache.containsKey(name)) {
                return atomCache[name]
            }
            val atom = X11.INSTANCE.XInternAtom(display, name, false)
            val validAtom = atom?.takeIf { it.toLong() != 0L }
            atomCache[name] = validAtom
            return validAtom
        }

        fun close() {
            runCatching { transientBuffer.close() }
            runCatching { X11.INSTANCE.XCloseDisplay(display) }
        }
    }

    @Synchronized
    private fun ensureSession(): X11Session? {
        session?.let { return it }
        if (isWaylandSession()) return null
        val display = X11.INSTANCE.XOpenDisplay(null) ?: return null
        val root = X11.INSTANCE.XDefaultRootWindow(display)
        return X11Session(display, root).also { session = it }
    }

    @Synchronized
    private fun closeSession() {
        session?.close()
        session = null
        lookupCache.clear()
    }

    @Synchronized
    override fun isAvailable(): Boolean = runCatching {
        if (isWaylandSession()) return@runCatching false
        ensureSession() != null
    }.getOrDefault(false)

    @Synchronized
    override fun findWindowState(serial: String): ScrcpyWindowState = runCatching {
        val currentSession = ensureSession() ?: return@runCatching ScrcpyWindowState.NotFound
        val clientList = readClientStackingList(currentSession)

        if (clientList.isNotEmpty()) {
            val matchedId = lookupCache.findInClientList(serial, clientList) { windowId ->
                val title = fetchTitle(currentSession, X11.Window(windowId))
                title != null && ControlPadRules.matchesScrcpyWindowTitle(title, serial)
            }
            if (matchedId != null) {
                val state = inspectMatchedWindow(currentSession, X11.Window(matchedId))
                if (state != null) {
                    return@runCatching state
                }
                lookupCache.invalidate(serial)
            }

            // 窗口管理器支持 _NET_CLIENT_LIST_STACKING 但列表中未找到时，节流后再回退递归扫描
            if (!lookupCache.shouldAllowRecursiveFallback(serial, System.currentTimeMillis())) {
                return@runCatching ScrcpyWindowState.NotFound
            }
        }

        findRecursive(currentSession, currentSession.root, serial, 0) ?: ScrcpyWindowState.NotFound
    }.getOrElse {
        // 发生底层异常时主动重置连接，确保下一次轮询可自动恢复
        closeSession()
        ScrcpyWindowState.NotFound
    }

    @Synchronized
    override fun syncPadZOrder(
        padWindow: Window,
        mirrorHandle: ScrcpyWindowHandle,
        mirrorAlwaysOnTop: Boolean
    ) {
        val padWindowId = readAwtWindowId(padWindow)
        if (padWindowId == 0L || mirrorHandle.clientId == 0L) return

        val currentSession = ensureSession() ?: return
        runCatching {
            val display = currentSession.display
            val root = currentSession.root
            val padX11Window = X11.Window(padWindowId)
            val mirrorClientWindow = X11.Window(mirrorHandle.clientId)

            var needsFlush = false

            // 1. 核验并维护瞬态父窗口关系（某些窗口管理器如 Mutter 在父窗口最小化时会清除该属性，
            //    因此直接读取真实 X11 属性判断是否缺失，仅在不一致时补写）
            if (USE_TRANSIENT_FOR_HINT && readTransientFor(currentSession, padX11Window) != mirrorHandle.clientId) {
                setTransientFor(currentSession, padX11Window, mirrorHandle.clientId)
                needsFlush = true
            }

            // 2. 校验全局堆叠列表与置顶层状态，由纯规则决定是否需要重排
            val stack = readClientStackingList(currentSession)
            val padAlwaysOnTop = hasNetWmState(currentSession, padX11Window, "_NET_WM_STATE_ABOVE")
            val windowAboveMirror = ControlPadRules.findWindowAboveInStack(stack, mirrorHandle.clientId)
            val windowAboveAlwaysOnTop = windowAboveMirror != null &&
                hasNetWmState(currentSession, X11.Window(windowAboveMirror), "_NET_WM_STATE_ABOVE")

            val action = ControlPadRules.planPadZOrder(
                padWindowId = padWindowId,
                padAlwaysOnTop = padAlwaysOnTop,
                mirrorAlwaysOnTop = mirrorAlwaysOnTop,
                windowAboveMirrorId = windowAboveMirror,
                windowAboveMirrorAlwaysOnTop = windowAboveAlwaysOnTop
            )

            when (action) {
                PadZOrderAction.NoOp -> Unit
                PadZOrderAction.PlaceAtTopMost -> {
                    if (!padAlwaysOnTop) {
                        sendNetWmStateAbove(currentSession, padX11Window, enable = true)
                    }
                    sendRestackWindow(currentSession, padX11Window, mirrorClientWindow, X11.Above)
                    needsFlush = true
                }
                is PadZOrderAction.PlaceAtNormalTop -> {
                    if (action.demoteFromTopMost) {
                        sendNetWmStateAbove(currentSession, padX11Window, enable = false)
                    }
                    sendRestackWindow(currentSession, padX11Window, mirrorClientWindow, X11.Above)
                    needsFlush = true
                }
                is PadZOrderAction.PlaceBelowSibling -> {
                    if (action.changeTopMostBand) {
                        sendNetWmStateAbove(currentSession, padX11Window, enable = action.targetAlwaysOnTop)
                    }
                    // X11 下直接声明放在投屏窗口 Above，比放到兄弟窗口 Below 更贴合 WM 的 transient 堆叠语义
                    sendRestackWindow(currentSession, padX11Window, mirrorClientWindow, X11.Above)
                    needsFlush = true
                }
            }

            if (needsFlush) {
                X11.INSTANCE.XFlush(display)
            }
        }.onFailure {
            closeSession()
        }
    }

    @Synchronized
    override fun raiseMirrorBelowPad(
        padWindow: Window,
        mirrorHandle: ScrcpyWindowHandle
    ) {
        val padWindowId = readAwtWindowId(padWindow)
        if (padWindowId == 0L || mirrorHandle.clientId == 0L) return

        val currentSession = ensureSession() ?: return
        runCatching {
            val stack = readClientStackingList(currentSession)
            val windowBelowPad = ControlPadRules.findWindowBelowInStack(stack, padWindowId)
            if (!ControlPadRules.shouldRaiseMirrorBelowPad(mirrorHandle.clientId, windowBelowPad)) {
                return
            }

            // 将投屏窗口重排到控制条正下方，不抢占当前点击控制条产生的焦点事件
            val padX11Window = X11.Window(padWindowId)
            val mirrorClientWindow = X11.Window(mirrorHandle.clientId)
            sendRestackWindow(currentSession, mirrorClientWindow, padX11Window, X11.Below)
            X11.INSTANCE.XFlush(currentSession.display)
        }.onFailure {
            closeSession()
        }
    }

    @Synchronized
    override fun clearPadBinding(padWindow: Window) {
        val padWindowId = readAwtWindowId(padWindow)
        if (padWindowId == 0L) return

        val currentSession = ensureSession() ?: return
        runCatching {
            val padX11Window = X11.Window(padWindowId)
            if (readTransientFor(currentSession, padX11Window) != null) {
                X11.INSTANCE.XDeleteProperty(currentSession.display, padX11Window, X11.XA_WM_TRANSIENT_FOR)
                X11.INSTANCE.XFlush(currentSession.display)
            }
        }.onFailure {
            closeSession()
        }
    }

    private fun readAwtWindowId(window: Window): Long {
        if (!window.isDisplayable) return 0L
        return runCatching { Native.getWindowID(window) }.getOrDefault(0L)
    }

    private fun isWaylandSession(): Boolean {
        val sessionType = System.getenv("XDG_SESSION_TYPE")?.lowercase()
        return sessionType == "wayland" || !System.getenv("WAYLAND_DISPLAY").isNullOrBlank()
    }

    /**
     * 读取控制条当前在 X11 上实际绑定的 WM_TRANSIENT_FOR 目标窗口 ID。
     */
    private fun readTransientFor(session: X11Session, padWindow: X11.Window): Long? {
        session.propertyPtr.value = null
        val status = X11.INSTANCE.XGetWindowProperty(
            session.display,
            padWindow,
            X11.XA_WM_TRANSIENT_FOR,
            NativeLong(0),
            NativeLong(1),
            false,
            X11.XA_WINDOW,
            session.actualType,
            session.actualFormat,
            session.itemCount,
            session.bytesAfter,
            session.propertyPtr
        )
        if (status != X11.Success) return null

        val pointer = session.propertyPtr.value ?: return null
        return try {
            if (session.actualFormat.value != 32 || session.itemCount.value.toLong() < 1) {
                null
            } else {
                pointer.getNativeLong(0).toLong().takeIf { it != 0L }
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.propertyPtr.value = null
        }
    }

    /**
     * 写入 ICCCM 的 WM_TRANSIENT_FOR 属性，声明控制条依附于投屏窗口。
     * X11 32-bit 属性在 64 位平台上按 NativeLong（8 字节）传递缓冲区。
     */
    private fun setTransientFor(session: X11Session, padWindow: X11.Window, mirrorClientId: Long) {
        session.transientBuffer.setNativeLong(0, NativeLong(mirrorClientId))
        X11.INSTANCE.XChangeProperty(
            session.display,
            padWindow,
            X11.XA_WM_TRANSIENT_FOR,
            X11.XA_WINDOW,
            32,
            X11.PropModeReplace,
            session.transientBuffer,
            1
        )
    }

    /**
     * 向根窗口发送 EWMH _NET_RESTACK_WINDOW 消息，调整 targetWindow 相对于 siblingWindow 的堆叠位置。
     */
    private fun sendRestackWindow(
        session: X11Session,
        targetWindow: X11.Window,
        siblingWindow: X11.Window,
        stackMode: Int
    ) {
        val atom = session.internAtom("_NET_RESTACK_WINDOW") ?: return
        sendRootClientMessage(
            session = session,
            targetWindow = targetWindow,
            messageType = atom,
            d0 = EWMH_SOURCE_PAGER,
            d1 = siblingWindow.toLong(),
            d2 = stackMode.toLong(),
            d3 = 0L,
            d4 = 0L
        )
    }

    /**
     * 向根窗口发送 EWMH _NET_WM_STATE 消息，开启或关闭窗口的 _NET_WM_STATE_ABOVE 置顶状态。
     */
    private fun sendNetWmStateAbove(
        session: X11Session,
        targetWindow: X11.Window,
        enable: Boolean
    ) {
        val stateAtom = session.internAtom("_NET_WM_STATE") ?: return
        val aboveAtom = session.internAtom("_NET_WM_STATE_ABOVE") ?: return
        sendRootClientMessage(
            session = session,
            targetWindow = targetWindow,
            messageType = stateAtom,
            d0 = if (enable) NET_WM_STATE_ADD else NET_WM_STATE_REMOVE,
            d1 = aboveAtom.toLong(),
            d2 = 0L,
            d3 = EWMH_SOURCE_PAGER,
            d4 = 0L
        )
    }

    private fun sendRootClientMessage(
        session: X11Session,
        targetWindow: X11.Window,
        messageType: X11.Atom,
        d0: Long,
        d1: Long,
        d2: Long,
        d3: Long,
        d4: Long
    ) {
        val xEvent = X11.XEvent()
        xEvent.type = X11.ClientMessage
        xEvent.setType(X11.XClientMessageEvent::class.java)
        xEvent.xclient.type = X11.ClientMessage
        xEvent.xclient.window = targetWindow
        xEvent.xclient.message_type = messageType
        xEvent.xclient.format = 32
        xEvent.xclient.data.setType(Array<NativeLong>::class.java)
        xEvent.xclient.data.l[0] = NativeLong(d0)
        xEvent.xclient.data.l[1] = NativeLong(d1)
        xEvent.xclient.data.l[2] = NativeLong(d2)
        xEvent.xclient.data.l[3] = NativeLong(d3)
        xEvent.xclient.data.l[4] = NativeLong(d4)

        val mask = NativeLong((X11.SubstructureRedirectMask or X11.SubstructureNotifyMask).toLong())
        X11.INSTANCE.XSendEvent(session.display, session.root, 0, mask, xEvent)
    }

    /**
     * 读取根窗口上的 _NET_CLIENT_LIST_STACKING，返回按 Z 轴从底到顶排序的客户端窗口 ID 列表。
     */
    private fun readClientStackingList(session: X11Session): List<Long> {
        val atom = session.internAtom("_NET_CLIENT_LIST_STACKING") ?: return emptyList()

        session.propertyPtr.value = null
        val status = X11.INSTANCE.XGetWindowProperty(
            session.display,
            session.root,
            atom,
            NativeLong(0),
            NativeLong(512),
            false,
            X11.XA_WINDOW,
            session.actualType,
            session.actualFormat,
            session.itemCount,
            session.bytesAfter,
            session.propertyPtr
        )
        if (status != X11.Success) return emptyList()

        val pointer = session.propertyPtr.value ?: return emptyList()
        return try {
            if (session.actualFormat.value != 32 || session.itemCount.value.toLong() < 1) {
                emptyList()
            } else {
                val count = session.itemCount.value.toInt().coerceAtMost(512)
                val stride = Native.LONG_SIZE.toLong()
                List(count) { index ->
                    pointer.getNativeLong(index * stride).toLong()
                }
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.propertyPtr.value = null
        }
    }

    /**
     * 读取已匹配投屏窗口的可见性、外框几何与置顶状态。
     */
    private fun inspectMatchedWindow(session: X11Session, window: X11.Window): ScrcpyWindowState? {
        val attributes = session.windowAttributes
        if (X11.INSTANCE.XGetWindowAttributes(session.display, window, attributes) == 0 ||
            attributes.width <= 0 || attributes.height <= 0
        ) {
            return null
        }

        if (isWindowHidden(session, window, attributes)) {
            return ScrcpyWindowState.Hidden
        }

        val mirrorAlwaysOnTop = hasNetWmState(session, window, "_NET_WM_STATE_ABOVE")
        if (!X11.INSTANCE.XTranslateCoordinates(
                session.display, window, session.root, 0, 0,
                session.coordX, session.coordY, session.coordChild
            )
        ) {
            return null
        }

        val contentX = session.coordX.value
        val contentY = session.coordY.value
        val contentWidth = attributes.width
        val contentHeight = attributes.height

        val outerFrame = findOuterFrame(session, window)
        val handle = ScrcpyWindowHandle(
            clientId = window.toLong(),
            frameId = outerFrame?.toLong()
        )

        // 优先取窗口管理器包在客户区外层的 frame 几何，
        // 这样顶部和右侧对齐的是用户看到的整扇窗口，而不只是内容区。
        if (outerFrame != null) {
            val outerAttributes = session.outerAttributes
            if (X11.INSTANCE.XGetWindowAttributes(session.display, outerFrame, outerAttributes) != 0 &&
                outerAttributes.map_state == X11.IsViewable &&
                outerAttributes.width > 0 && outerAttributes.height > 0 &&
                X11.INSTANCE.XTranslateCoordinates(
                    session.display, outerFrame, session.root, 0, 0,
                    session.coordX, session.coordY, session.coordChild
                )
            ) {
                val mirrorBounds = ScrcpyWindowBounds(
                    x = session.coordX.value,
                    y = session.coordY.value,
                    width = outerAttributes.width,
                    height = outerAttributes.height
                )
                return ScrcpyWindowState.Visible(
                    bounds = mirrorBounds,
                    handle = handle,
                    isAlwaysOnTop = mirrorAlwaysOnTop
                )
            }
        }

        // 某些窗口管理器没有提供 frame 时退回内容区，并尝试补偿边框
        val extents = readFrameExtents(session, window)
        val left = extents?.left ?: 0
        val right = extents?.right ?: 0
        val top = extents?.top ?: 0
        val bottom = extents?.bottom ?: 0
        val mirrorBounds = ScrcpyWindowBounds(
            x = contentX - left,
            y = contentY - top,
            width = contentWidth + left + right,
            height = contentHeight + top + bottom
        )
        return ScrcpyWindowState.Visible(
            bounds = mirrorBounds,
            handle = handle,
            isAlwaysOnTop = mirrorAlwaysOnTop
        )
    }

    /**
     * 兜底递归查找窗口树。仅在窗口管理器未提供 _NET_CLIENT_LIST_STACKING，或平铺列表中未找到且满足节流间隔时调用。
     */
    private fun findRecursive(
        session: X11Session,
        window: X11.Window,
        serial: String,
        depth: Int
    ): ScrcpyWindowState? {
        if (depth > 16) return null

        val title = fetchTitle(session, window)
        if (title != null && ControlPadRules.matchesScrcpyWindowTitle(title, serial)) {
            val state = inspectMatchedWindow(session, window)
            if (state != null) {
                lookupCache.remember(serial, window.toLong())
                return state
            }
        }

        for (child in queryChildren(session, window)) {
            val found = findRecursive(session, child, serial, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /**
     * 判断客户窗口是否已最小化或隐藏。
     *
     * 部分窗口管理器（GNOME/mutter）最小化时不会 unmap 客户窗口，
     * map_state 仍然是 IsViewable，因此不能只看映射状态：
     * 1. ICCCM 的 WM_STATE 为 Iconic 表示已最小化；
     * 2. EWMH 的 _NET_WM_STATE_HIDDEN 作为兜底；
     * 3. map_state 不是 IsViewable 时说明窗口被 unmap，同样视为隐藏。
     */
    private fun isWindowHidden(
        session: X11Session,
        window: X11.Window,
        attributes: X11.XWindowAttributes
    ): Boolean {
        if (attributes.map_state != X11.IsViewable) return true
        return readWmState(session, window) == ICONIC_STATE ||
            hasNetWmState(session, window, "_NET_WM_STATE_HIDDEN")
    }

    /**
     * 读取 ICCCM 的 WM_STATE 属性。
     */
    private fun readWmState(session: X11Session, window: X11.Window): Long? {
        val atom = session.internAtom("WM_STATE") ?: return null

        session.propertyPtr.value = null
        val status = X11.INSTANCE.XGetWindowProperty(
            session.display,
            window,
            atom,
            NativeLong(0),
            NativeLong(2),
            false,
            atom,
            session.actualType,
            session.actualFormat,
            session.itemCount,
            session.bytesAfter,
            session.propertyPtr
        )
        if (status != X11.Success) return null

        val pointer = session.propertyPtr.value ?: return null
        return try {
            if (session.actualFormat.value != 32 || session.itemCount.value.toLong() < 1) {
                null
            } else {
                pointer.getLong(0)
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.propertyPtr.value = null
        }
    }

    /**
     * 判断 _NET_WM_STATE 列表中是否包含指定状态（例如 _NET_WM_STATE_HIDDEN 或 _NET_WM_STATE_ABOVE）。
     */
    private fun hasNetWmState(session: X11Session, window: X11.Window, stateName: String): Boolean {
        val propertyAtom = session.internAtom("_NET_WM_STATE") ?: return false
        val stateAtom = session.internAtom(stateName) ?: return false

        session.propertyPtr.value = null
        val status = X11.INSTANCE.XGetWindowProperty(
            session.display,
            window,
            propertyAtom,
            NativeLong(0),
            NativeLong(16),
            false,
            X11.XA_ATOM,
            session.actualType,
            session.actualFormat,
            session.itemCount,
            session.bytesAfter,
            session.propertyPtr
        )
        if (status != X11.Success) return false

        val pointer = session.propertyPtr.value ?: return false
        return try {
            if (session.actualFormat.value != 32 || session.itemCount.value.toLong() < 1) {
                false
            } else {
                val count = session.itemCount.value.toInt().coerceAtMost(16)
                val stride = Native.LONG_SIZE.toLong()
                (0 until count).any { index ->
                    pointer.getLong(index * stride) == stateAtom.toLong()
                }
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.propertyPtr.value = null
        }
    }

    private fun queryChildren(session: X11Session, window: X11.Window): List<X11.Window> {
        session.childrenPtr.value = null
        if (X11.INSTANCE.XQueryTree(
                session.display,
                window,
                session.rootReturn,
                session.parentReturn,
                session.childrenPtr,
                session.childCount
            ) == 0
        ) {
            return emptyList()
        }
        val pointer = session.childrenPtr.value ?: return emptyList()
        return try {
            val count = session.childCount.value.coerceAtLeast(0)
            List(count) { index ->
                val offset = index.toLong() * Native.LONG_SIZE
                X11.Window(pointer.getNativeLong(offset).toLong())
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.childrenPtr.value = null
        }
    }

    /**
     * 向上找到窗口管理器的装饰 frame；如果窗口直接挂在 root 下则返回自身。
     */
    private fun findOuterFrame(
        session: X11Session,
        window: X11.Window
    ): X11.Window? {
        var current = window
        repeat(8) {
            session.childrenPtr.value = null
            if (X11.INSTANCE.XQueryTree(
                    session.display,
                    current,
                    session.rootReturn,
                    session.parentReturn,
                    session.childrenPtr,
                    session.childCount
                ) == 0
            ) {
                return null
            }
            session.childrenPtr.value?.let {
                X11.INSTANCE.XFree(it)
                session.childrenPtr.value = null
            }

            val parent = session.parentReturn.value ?: return current
            if (parent.toLong() == session.root.toLong() || parent.toLong() == 0L) {
                return current
            }
            current = parent
        }
        return null
    }

    /**
     * 读取窗口管理器边框大小。没有 _NET_FRAME_EXTENTS 时退回内容区坐标。
     */
    private fun readFrameExtents(session: X11Session, window: X11.Window): FrameExtents? {
        val atom = session.internAtom("_NET_FRAME_EXTENTS") ?: return null

        session.propertyPtr.value = null
        val status = X11.INSTANCE.XGetWindowProperty(
            session.display,
            window,
            atom,
            NativeLong(0),
            NativeLong(4),
            false,
            X11.XA_CARDINAL,
            session.actualType,
            session.actualFormat,
            session.itemCount,
            session.bytesAfter,
            session.propertyPtr
        )
        if (status != X11.Success) return null

        val pointer = session.propertyPtr.value ?: return null
        return try {
            if (session.actualFormat.value != 32 || session.itemCount.value.toLong() < 4) {
                null
            } else {
                val stride = Native.LONG_SIZE.toLong()
                val values = IntArray(4) { index ->
                    pointer.getLong(index * stride).toInt()
                }
                if (values.all { it in 0..500 }) {
                    FrameExtents(
                        left = values[0],
                        right = values[1],
                        top = values[2],
                        bottom = values[3]
                    )
                } else {
                    null
                }
            }
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.propertyPtr.value = null
        }
    }

    private fun fetchTitle(session: X11Session, window: X11.Window): String? {
        session.namePtr.value = null
        if (X11.INSTANCE.XFetchName(session.display, window, session.namePtr) == 0) return null
        val pointer = session.namePtr.value ?: return null
        return try {
            pointer.getString(0)
        } finally {
            X11.INSTANCE.XFree(pointer)
            session.namePtr.value = null
        }
    }
}

private data class FrameExtents(
    val left: Int,
    val right: Int,
    val top: Int,
    val bottom: Int
)
