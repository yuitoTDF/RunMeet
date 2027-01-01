package dev.runmeet

import com.sun.jna.*
import com.sun.jna.platform.win32.*
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.lang.ref.Reference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class SystemAudioMode(val label: String) {
    OFF("不共享音频"),
    SYSTEM("全部设备音频"),
    WINDOW("仅该窗口音频")
}

internal fun windowProcessId(windowId: Long): Int? {
    if (windowId == 0L) return null
    return runCatching {
        val hwnd = WinDef.HWND(Pointer.createConstant(windowId))
        val pid = IntByReference()
        User32.INSTANCE.GetWindowThreadProcessId(hwnd, pid)
        pid.value.takeIf { it > 0 }
    }.getOrNull()
}

internal fun currentProcessId(): Int = Kernel32.INSTANCE.GetCurrentProcessId()

internal fun setKeepAwake(active: Boolean) {
    runCatching {
        val flags = if (active) {
            WinBase.ES_CONTINUOUS or WinBase.ES_DISPLAY_REQUIRED or WinBase.ES_SYSTEM_REQUIRED
        } else {
            WinBase.ES_CONTINUOUS
        }
        Kernel32.INSTANCE.SetThreadExecutionState(flags)
    }
}

private interface Mmdevapi : StdCallLibrary {
    fun ActivateAudioInterfaceAsync(
        deviceInterfacePath: WString,
        riid: Pointer,
        activationParams: Pointer,
        completionHandler: Pointer,
        activationOperation: PointerByReference
    ): Int

    companion object {
        val INSTANCE: Mmdevapi = Native.load("mmdevapi", Mmdevapi::class.java, W32APIOptions.DEFAULT_OPTIONS)
    }
}

private interface ComQueryInterface : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, riid: Pointer, ppv: PointerByReference): Int
}

private interface ComRefCount : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer): Int
}

private interface ComActivateCompleted : StdCallLibrary.StdCallCallback {
    fun invoke(self: Pointer, op: Pointer): Int
}

/**
 * Captures Windows playback audio via WASAPI Loopback as 48 kHz, 16-bit, stereo PCM in 10 ms (1920-byte) frames.
 *
 * On Windows 10 2004+ / Windows 11, uses Process Loopback (`VAD\Process_Loopback`) to either:
 * - exclude RunMeet's own process tree (capturing all system audio with zero remote-voice echo), or
 * - include only the shared window's process tree (application-isolated audio capture).
 *
 * Automatically falls back to standard default render endpoint loopback on older Windows builds.
 */
internal class WasapiLoopback(
    private val targetPid: Int,
    private val includeTargetTree: Boolean,
    private val onFrame: (ByteArray) -> Unit,
    private val onError: (String) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 2
        const val BITS_PER_SAMPLE = 16
        const val FRAMES_PER_10MS = SAMPLE_RATE / 100
        const val BYTES_PER_FRAME = CHANNELS * (BITS_PER_SAMPLE / 8)
        const val CHUNK_BYTES = FRAMES_PER_10MS * BYTES_PER_FRAME

        private const val S_OK = 0
        private const val E_NOINTERFACE = 0x80004002.toInt()
        private const val AUDCLNT_E_DEVICE_INVALIDATED = 0x88890004.toInt()

        private const val AUDCLNT_SHAREMODE_SHARED = 0
        private const val AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000
        private const val AUDCLNT_STREAMFLAGS_EVENTCALLBACK = 0x00040000
        private const val AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM = 0x80000000.toInt()
        private const val AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY = 0x08000000
        private const val AUDCLNT_BUFFERFLAGS_SILENT = 0x00000002

        private const val VT_BLOB: Short = 65
        private const val ACTIVATION_TYPE_PROCESS_LOOPBACK = 1
        private const val MODE_INCLUDE_TREE = 0
        private const val MODE_EXCLUDE_TREE = 1

        private val IID_IUNKNOWN = Guid.IID("{00000000-0000-0000-C000-000000000046}")
        private val IID_IAGILE_OBJECT = Guid.IID("{94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90}")
        private val IID_COMPLETION_HANDLER = Guid.IID("{41D949AB-9862-444A-80F6-C261334DA5EB}")
        private val IID_IAUDIO_CLIENT = Guid.IID("{1CB9AD4C-DBFA-4c32-B178-C2F568A703B2}")
        private val IID_IAUDIO_CAPTURE_CLIENT = Guid.IID("{C8ADBD64-E71E-48a0-A4DE-185C395CD317}")
        private val CLSID_MMDEVICE_ENUMERATOR = Guid.CLSID("{BCDE0395-E52F-467C-8E3D-C4579291692E}")
        private val IID_IMMDEVICE_ENUMERATOR = Guid.IID("{A95664D2-9614-4F35-A746-DE8DB63617E6}")

        private fun guidBytes(g: Guid.GUID): ByteArray {
            g.write()
            return g.pointer.getByteArray(0, 16)
        }

        private fun guidMemory(g: Guid.GUID): Memory = Memory(16).apply { write(0, guidBytes(g), 0, 16) }

        private fun guidEquals(ptr: Pointer, expected: ByteArray): Boolean {
            val actual = ptr.getByteArray(0, 16)
            for (i in 0 until 16) if (actual[i] != expected[i]) return false
            return true
        }

        private fun vtableCall(comObj: Pointer, index: Int, vararg args: Any): Int {
            val vtbl = comObj.getPointer(0)
            val fn = com.sun.jna.Function.getFunction(vtbl.getPointer(index.toLong() * Native.POINTER_SIZE), com.sun.jna.Function.ALT_CONVENTION)
            val all = Array<Any>(args.size + 1) { if (it == 0) comObj else args[it - 1] }
            return fn.invokeInt(all)
        }

        private fun releaseCom(ptr: Pointer?) {
            if (ptr != null && ptr != Pointer.NULL) runCatching { vtableCall(ptr, 2) }
        }
    }

    private val running = AtomicBoolean(false)
    @Volatile private var stopEvent: WinNT.HANDLE? = null
    @Volatile private var thread: Thread? = null
    @Volatile var usingProcessLoopback: Boolean = false
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val ready = CompletableFuture<Throwable?>()
        val ev = Kernel32.INSTANCE.CreateEvent(null, true, false, null)
        stopEvent = ev
        val worker = Thread({
            var comInited = false
            try {
                val hr = Ole32.INSTANCE.CoInitializeEx(Pointer.NULL, Ole32.COINIT_MULTITHREADED).toInt()
                comInited = hr == S_OK || hr == 1 // S_OK or S_FALSE
                captureLoop(ready, ev)
            } catch (t: Throwable) {
                if (!ready.isDone) ready.complete(t)
                else if (running.get()) onError(t.message ?: "设备音频采集中断")
            } finally {
                if (comInited) runCatching { Ole32.INSTANCE.CoUninitialize() }
            }
        }, "runmeet-wasapi-loopback").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY - 1
        }
        thread = worker
        worker.start()
        val err = runCatching { ready.get(5, TimeUnit.SECONDS) }.getOrElse { it }
        if (err != null) {
            stop()
            throw if (err is Exception) err else RuntimeException(err)
        }
    }

    fun stop() {
        running.set(false)
        stopEvent?.let { runCatching { Kernel32.INSTANCE.SetEvent(it) } }
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1500) }
        }
        val ev = stopEvent
        stopEvent = null
        if (ev != null) runCatching { Kernel32.INSTANCE.CloseHandle(ev) }
    }

    private fun captureLoop(ready: CompletableFuture<Throwable?>, stopEv: WinNT.HANDLE) {
        var retries = 0
        while (running.get()) {
            var audioClient: Pointer? = null
            var captureClient: Pointer? = null
            var dataEvent: WinNT.HANDLE? = null
            var useEvent = false
            try {
                val activated = runCatching { activateProcessLoopback() }.getOrNull()
                if (activated != null) {
                    audioClient = activated
                    usingProcessLoopback = true
                    useEvent = true
                } else {
                    audioClient = activateDefaultRenderDevice()
                    usingProcessLoopback = false
                    useEvent = false
                }

                val wfx = Memory(18).apply {
                    setShort(0, 1) // WAVE_FORMAT_PCM
                    setShort(2, CHANNELS.toShort())
                    setInt(4, SAMPLE_RATE)
                    setInt(8, SAMPLE_RATE * BYTES_PER_FRAME)
                    setShort(12, BYTES_PER_FRAME.toShort())
                    setShort(14, BITS_PER_SAMPLE.toShort())
                    setShort(16, 0)
                }

                var flags = AUDCLNT_STREAMFLAGS_LOOPBACK or AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM or AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY
                if (useEvent) flags = flags or AUDCLNT_STREAMFLAGS_EVENTCALLBACK

                val bufferDuration100ns = if (useEvent) 200_000L else 400_000L // 20ms / 40ms
                val initHr = vtableCall(audioClient, 3, AUDCLNT_SHAREMODE_SHARED, flags, bufferDuration100ns, 0L, wfx, Pointer.NULL)
                if (initHr < 0) error("无法初始化设备音频采集 (0x${Integer.toHexString(initHr)})")

                if (useEvent) {
                    dataEvent = Kernel32.INSTANCE.CreateEvent(null, false, false, null)
                    val evHr = vtableCall(audioClient, 13, dataEvent.pointer)
                    if (evHr < 0) error("无法绑定音频事件句柄 (0x${Integer.toHexString(evHr)})")
                }

                val capRef = PointerByReference()
                val capGuid = guidMemory(IID_IAUDIO_CAPTURE_CLIENT)
                val svcHr = vtableCall(audioClient, 14, capGuid, capRef)
                if (svcHr < 0 || capRef.value == null) error("无法获取音频采集服务 (0x${Integer.toHexString(svcHr)})")
                captureClient = capRef.value

                val startHr = vtableCall(audioClient, 10)
                if (startHr < 0) error("无法启动设备音频采集 (0x${Integer.toHexString(startHr)})")

                retries = 0
                if (!ready.isDone) ready.complete(null)

                val chunk = ByteArray(CHUNK_BYTES)
                var offset = 0
                val nextFrames = IntByReference()
                val dataPtr = PointerByReference()
                val numFrames = IntByReference()
                val bufFlags = IntByReference()
                val devPos = LongByReference()
                val qpcPos = LongByReference()
                val waitHandles = if (dataEvent != null) arrayOf(stopEv, dataEvent) else null

                while (running.get()) {
                    if (waitHandles != null) {
                        val waitRes = Kernel32.INSTANCE.WaitForMultipleObjects(waitHandles.size, waitHandles, false, 15)
                        if (waitRes == WinBase.WAIT_OBJECT_0) break
                    } else {
                        val waitRes = Kernel32.INSTANCE.WaitForSingleObject(stopEv, 10)
                        if (waitRes == WinBase.WAIT_OBJECT_0) break
                    }

                    var invalidated = false
                    while (running.get()) {
                        val pkHr = vtableCall(captureClient, 5, nextFrames)
                        if (pkHr == AUDCLNT_E_DEVICE_INVALIDATED) {
                            invalidated = true
                            break
                        }
                        if (pkHr < 0 || nextFrames.value <= 0) break

                        val gbHr = vtableCall(captureClient, 3, dataPtr, numFrames, bufFlags, devPos, qpcPos)
                        if (gbHr == AUDCLNT_E_DEVICE_INVALIDATED) {
                            invalidated = true
                            break
                        }
                        if (gbHr < 0) break

                        val frames = numFrames.value
                        val byteCount = frames * BYTES_PER_FRAME
                        val silent = (bufFlags.value and AUDCLNT_BUFFERFLAGS_SILENT) != 0
                        val raw = if (!silent && dataPtr.value != null && byteCount > 0) {
                            dataPtr.value.getByteArray(0, byteCount)
                        } else null
                        vtableCall(captureClient, 4, frames)

                        var srcPos = 0
                        var remaining = byteCount
                        while (remaining > 0) {
                            val take = minOf(remaining, CHUNK_BYTES - offset)
                            if (raw != null) {
                                System.arraycopy(raw, srcPos, chunk, offset, take)
                            } else {
                                java.util.Arrays.fill(chunk, offset, offset + take, 0.toByte())
                            }
                            offset += take
                            srcPos += take
                            remaining -= take
                            if (offset == CHUNK_BYTES) {
                                onFrame(chunk.copyOf())
                                offset = 0
                            }
                        }
                    }
                    if (invalidated) break
                }
            } catch (t: Throwable) {
                if (!ready.isDone) {
                    ready.complete(t)
                    return
                }
                if (++retries > 3 || !running.get()) {
                    if (running.get()) onError(t.message ?: "设备音频采集已停止")
                    return
                }
                runCatching { Thread.sleep(250) }
            } finally {
                if (audioClient != null) runCatching { vtableCall(audioClient, 11) } // Stop
                releaseCom(captureClient)
                releaseCom(audioClient)
                if (dataEvent != null) runCatching { Kernel32.INSTANCE.CloseHandle(dataEvent) }
            }
        }
    }

    private fun activateProcessLoopback(): Pointer {
        val actParams = Memory(12).apply {
            setInt(0, ACTIVATION_TYPE_PROCESS_LOOPBACK)
            setInt(4, targetPid)
            setInt(8, if (includeTargetTree) MODE_INCLUDE_TREE else MODE_EXCLUDE_TREE)
        }
        val propVar = Memory(24).apply {
            clear()
            setShort(0, VT_BLOB)
            setInt(8, 12)
            setPointer(16, actParams)
        }

        val iUnknownBytes = guidBytes(IID_IUNKNOWN)
        val iAgileBytes = guidBytes(IID_IAGILE_OBJECT)
        val iHandlerBytes = guidBytes(IID_COMPLETION_HANDLER)

        val completed = CompletableFuture<Pointer>()
        val refs = AtomicInteger(1)
        val vtbl = Memory(4L * Native.POINTER_SIZE)
        val handlerObj = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtbl) }

        val qi = object : ComQueryInterface {
            override fun invoke(self: Pointer, riid: Pointer, ppv: PointerByReference): Int {
                return if (guidEquals(riid, iUnknownBytes) || guidEquals(riid, iAgileBytes) || guidEquals(riid, iHandlerBytes)) {
                    refs.incrementAndGet()
                    ppv.value = self
                    S_OK
                } else {
                    ppv.value = Pointer.NULL
                    E_NOINTERFACE
                }
            }
        }
        val addRef = object : ComRefCount {
            override fun invoke(self: Pointer): Int = refs.incrementAndGet()
        }
        val release = object : ComRefCount {
            override fun invoke(self: Pointer): Int = refs.decrementAndGet()
        }
        val onDone = object : ComActivateCompleted {
            override fun invoke(self: Pointer, op: Pointer): Int {
                completed.complete(op)
                return S_OK
            }
        }

        vtbl.setPointer(0L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(qi))
        vtbl.setPointer(1L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(addRef))
        vtbl.setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(release))
        vtbl.setPointer(3L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(onDone))

        val audioClientGuid = guidMemory(IID_IAUDIO_CLIENT)
        val asyncOpRef = PointerByReference()
        val hr = Mmdevapi.INSTANCE.ActivateAudioInterfaceAsync(
            WString("VAD\\Process_Loopback"),
            audioClientGuid,
            propVar,
            handlerObj,
            asyncOpRef
        )
        if (hr < 0) error("Process loopback unavailable (0x${Integer.toHexString(hr)})")
        try {
            val op = completed.get(4, TimeUnit.SECONDS)
            val actHr = IntByReference()
            val punkRef = PointerByReference()
            val gr = vtableCall(op, 3, actHr, punkRef)
            if (gr < 0 || actHr.value < 0 || punkRef.value == null) {
                error("Process loopback activation failed (0x${Integer.toHexString(actHr.value)})")
            }
            return punkRef.value
        } finally {
            releaseCom(asyncOpRef.value)
            // Keep strong refs alive past async completion
            Reference.reachabilityFence(qi)
            Reference.reachabilityFence(addRef)
            Reference.reachabilityFence(release)
            Reference.reachabilityFence(onDone)
            Reference.reachabilityFence(vtbl)
            Reference.reachabilityFence(handlerObj)
            Reference.reachabilityFence(actParams)
            Reference.reachabilityFence(propVar)
        }
    }

    private fun activateDefaultRenderDevice(): Pointer {
        val enumRef = PointerByReference()
        val hr = Ole32.INSTANCE.CoCreateInstance(
            CLSID_MMDEVICE_ENUMERATOR,
            null,
            WTypes.CLSCTX_ALL,
            IID_IMMDEVICE_ENUMERATOR,
            enumRef
        )
        if (hr.toInt() < 0 || enumRef.value == null) {
            error("无法创建系统音频设备枚举器 (0x${Integer.toHexString(hr.toInt())})")
        }
        val enumerator = enumRef.value
        var device: Pointer? = null
        try {
            val devRef = PointerByReference()
            // IMMDeviceEnumerator::GetDefaultAudioEndpoint(eRender=0, eConsole=0) -> vtable index 4
            val devHr = vtableCall(enumerator, 4, 0, 0, devRef)
            if (devHr < 0 || devRef.value == null) {
                error("未找到默认音频输出设备 (0x${Integer.toHexString(devHr)})")
            }
            device = devRef.value
            val clientRef = PointerByReference()
            val audioClientGuid = guidMemory(IID_IAUDIO_CLIENT)
            // IMMDevice::Activate(iid, CLSCTX_ALL, NULL, &client) -> vtable index 3
            val actHr = vtableCall(device, 3, audioClientGuid, WTypes.CLSCTX_ALL, Pointer.NULL, clientRef)
            if (actHr < 0 || clientRef.value == null) {
                error("无法激活系统音频输出设备 (0x${Integer.toHexString(actHr)})")
            }
            return clientRef.value
        } finally {
            releaseCom(device)
            releaseCom(enumerator)
        }
    }
}
