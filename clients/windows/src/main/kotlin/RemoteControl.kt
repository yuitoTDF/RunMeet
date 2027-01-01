package dev.runmeet

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.BaseTSD
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Injects approved remote pointer & keyboard events into the shared Windows screen or window
 * using DPI-aware Win32 SendInput (MOUSEEVENTF_VIRTUALDESK).
 */
internal class RemoteInputInjector {
    companion object {
        private const val MOUSEEVENTF_MOVE = 0x0001
        private const val MOUSEEVENTF_LEFTDOWN = 0x0002
        private const val MOUSEEVENTF_LEFTUP = 0x0004
        private const val MOUSEEVENTF_RIGHTDOWN = 0x0008
        private const val MOUSEEVENTF_RIGHTUP = 0x0010
        private const val MOUSEEVENTF_MIDDLEDOWN = 0x0020
        private const val MOUSEEVENTF_MIDDLEUP = 0x0040
        private const val MOUSEEVENTF_WHEEL = 0x0800
        private const val MOUSEEVENTF_VIRTUALDESK = 0x4000
        private const val MOUSEEVENTF_ABSOLUTE = 0x8000

        private const val KEYEVENTF_KEYUP = 0x0002
        private const val KEYEVENTF_UNICODE = 0x0004

        private const val SM_XVIRTUALSCREEN = 76
        private const val SM_YVIRTUALSCREEN = 77
        private const val SM_CXVIRTUALSCREEN = 78
        private const val SM_CYVIRTUALSCREEN = 79
    }

    private val heldKeys = mutableSetOf<Int>()
    private val heldButtons = mutableSetOf<Int>()

    private fun resolveTargetRect(sourceId: Long, isWindow: Boolean, screenIndex: Int): WinDef.RECT? {
        if (isWindow && sourceId != 0L) {
            val hwnd = WinDef.HWND(Pointer.createConstant(sourceId))
            val rect = WinDef.RECT()
            if (User32.INSTANCE.GetWindowRect(hwnd, rect) && rect.right > rect.left && rect.bottom > rect.top) {
                return rect
            }
            return null
        }
        val monitors = mutableListOf<WinDef.RECT>()
        User32.INSTANCE.EnumDisplayMonitors(null, null, { hMon, _, _, _ ->
            val info = WinUser.MONITORINFO()
            if (User32.INSTANCE.GetMonitorInfo(hMon, info).booleanValue()) {
                monitors.add(info.rcMonitor)
            }
            1
        }, WinDef.LPARAM(0))
        if (monitors.isNotEmpty()) {
            return monitors.getOrElse(screenIndex.coerceIn(0, monitors.lastIndex)) { monitors.first() }
        }
        val w = User32.INSTANCE.GetSystemMetrics(WinUser.SM_CXSCREEN)
        val h = User32.INSTANCE.GetSystemMetrics(WinUser.SM_CYSCREEN)
        return WinDef.RECT().apply { left = 0; top = 0; right = w; bottom = h }
    }

    private fun sendMouse(flags: Int, absX: Int = 0, absY: Int = 0, mouseData: Int = 0) {
        val input = WinUser.INPUT()
        input.type = WinDef.DWORD(WinUser.INPUT.INPUT_MOUSE.toLong())
        input.input.setType("mi")
        input.input.mi.dx = WinDef.LONG(absX.toLong())
        input.input.mi.dy = WinDef.LONG(absY.toLong())
        input.input.mi.mouseData = WinDef.DWORD(mouseData.toLong())
        input.input.mi.dwFlags = WinDef.DWORD(flags.toLong())
        input.input.mi.time = WinDef.DWORD(0)
        input.input.mi.dwExtraInfo = BaseTSD.ULONG_PTR(0)
        User32.INSTANCE.SendInput(WinDef.DWORD(1), arrayOf(input), input.size())
    }

    private fun sendKey(vk: Int, scan: Int, flags: Int) {
        val input = WinUser.INPUT()
        input.type = WinDef.DWORD(WinUser.INPUT.INPUT_KEYBOARD.toLong())
        input.input.setType("ki")
        input.input.ki.wVk = WinDef.WORD(vk.toLong())
        input.input.ki.wScan = WinDef.WORD(scan.toLong())
        input.input.ki.dwFlags = WinDef.DWORD(flags.toLong())
        input.input.ki.time = WinDef.DWORD(0)
        input.input.ki.dwExtraInfo = BaseTSD.ULONG_PTR(0)
        User32.INSTANCE.SendInput(WinDef.DWORD(1), arrayOf(input), input.size())
    }

    private fun toVirtualDesktop(xNorm: Double, yNorm: Double, rect: WinDef.RECT): Pair<Int, Int> {
        val sx = rect.left + (xNorm.coerceIn(0.0, 1.0) * (rect.right - rect.left)).roundToInt()
        val sy = rect.top + (yNorm.coerceIn(0.0, 1.0) * (rect.bottom - rect.top)).roundToInt()
        val vx = User32.INSTANCE.GetSystemMetrics(SM_XVIRTUALSCREEN)
        val vy = User32.INSTANCE.GetSystemMetrics(SM_YVIRTUALSCREEN)
        val vw = User32.INSTANCE.GetSystemMetrics(SM_CXVIRTUALSCREEN).coerceAtLeast(1)
        val vh = User32.INSTANCE.GetSystemMetrics(SM_CYVIRTUALSCREEN).coerceAtLeast(1)
        val ax = (((sx - vx).toDouble() * 65535.0) / (vw - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 65535)
        val ay = (((sy - vy).toDouble() * 65535.0) / (vh - 1).coerceAtLeast(1)).roundToInt().coerceIn(0, 65535)
        return ax to ay
    }

    @Synchronized
    fun handle(msg: JSONObject, sourceId: Long, isWindow: Boolean, screenIndex: Int) {
        val op = msg.optString("ctrl")
        if (op.isBlank()) return
        val rect = resolveTargetRect(sourceId, isWindow, screenIndex) ?: return

        when (op) {
            "move" -> {
                val (ax, ay) = toVirtualDesktop(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5), rect)
                sendMouse(MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK, ax, ay)
            }
            "down", "up" -> {
                val (ax, ay) = toVirtualDesktop(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5), rect)
                if (op == "down" && isWindow && sourceId != 0L) {
                    runCatching { User32.INSTANCE.SetForegroundWindow(WinDef.HWND(Pointer.createConstant(sourceId))) }
                }
                val btn = msg.optInt("btn", 1)
                val flag = when (btn) {
                    2 -> if (op == "down") MOUSEEVENTF_RIGHTDOWN else MOUSEEVENTF_RIGHTUP
                    3 -> if (op == "down") MOUSEEVENTF_MIDDLEDOWN else MOUSEEVENTF_MIDDLEUP
                    else -> if (op == "down") MOUSEEVENTF_LEFTDOWN else MOUSEEVENTF_LEFTUP
                }
                if (op == "down") heldButtons.add(btn) else heldButtons.remove(btn)
                sendMouse(MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK or flag, ax, ay)
            }
            "wheel" -> {
                val (ax, ay) = toVirtualDesktop(msg.optDouble("x", 0.5), msg.optDouble("y", 0.5), rect)
                val dy = msg.optInt("dy", 0).coerceIn(-600, 600)
                if (dy != 0) {
                    sendMouse(MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK or MOUSEEVENTF_WHEEL, ax, ay, dy)
                }
            }
            "key" -> {
                val vk = msg.optInt("vk", 0)
                if (vk in 1..254) {
                    val down = msg.optBoolean("down", true)
                    if (down) heldKeys.add(vk) else heldKeys.remove(vk)
                    sendKey(vk, 0, if (down) 0 else KEYEVENTF_KEYUP)
                }
            }
            "text" -> {
                val ch = msg.optString("ch")
                for (c in ch) {
                    sendKey(0, c.code, KEYEVENTF_UNICODE)
                    sendKey(0, c.code, KEYEVENTF_UNICODE or KEYEVENTF_KEYUP)
                }
            }
        }
    }

    @Synchronized
    fun releaseAll() {
        heldButtons.toList().forEach { btn ->
            val flag = when (btn) {
                2 -> MOUSEEVENTF_RIGHTUP
                3 -> MOUSEEVENTF_MIDDLEUP
                else -> MOUSEEVENTF_LEFTUP
            }
            runCatching { sendMouse(flag) }
        }
        heldButtons.clear()
        heldKeys.toList().forEach { vk ->
            runCatching { sendKey(vk, 0, KEYEVENTF_KEYUP) }
        }
        heldKeys.clear()
    }
}
