package me.phie.tawc.gamepad

import android.content.Context
import android.hardware.input.InputManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import me.phie.tawc.AppPaths
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Game controllers for Linux apps: up to [PadLayout.SLOTS] Android
 * controllers show up as `/dev/input/event0..3` (notes/gamepads.md).
 *
 * - [onKeyEvent] / [onMotionEvent] take controller input where TAWC's
 *   windows receive it ([me.phie.tawc.compositor.CompositorActivity]);
 *   what they take never reaches the keyboard path.
 * - Hot plug follows [InputManager.InputDeviceListener]; a slot is
 *   also assigned when an unknown controller's first event arrives.
 * - Each slot has a broker on the abstract socket
 *   [PadLayout.socketName]; tawcroot connects once per `open()` (a
 *   stream of `input_event`s) and per state query.
 * - [AppPaths.gamepadDir] holds one sparse marker `event<N>` per
 *   connected slot; tawcroot binds it read-only at `/dev/input`, so
 *   Linux apps list and inotify-watch it natively.
 */
object Gamepads : InputManager.InputDeviceListener {
    private const val TAG = "tawc"
    private const val MAX_STREAMS = 16
    private const val QUEUE = 64
    private const val HELLO_TIMEOUT_MS = 500

    /** Which Android axes feed the right stick and the triggers. */
    internal class AxisMap(
        val rightX: Int,
        val rightY: Int,
        val leftTrigger: IntArray,
        val rightTrigger: IntArray,
        /** Triggers on centred axes (-1 at rest). */
        val centredTriggers: Boolean,
    ) {
        companion object {
            /** Android's own layout for known pads (its key layout files). */
            val STANDARD = AxisMap(
                MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
                intArrayOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE),
                intArrayOf(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS),
                false,
            )

            /**
             * [STANDARD], unless the pad has no trigger axes but RX/RY: a
             * generic HID pad with xpad's layout, which Android leaves at
             * its raw codes (right stick on RX/RY, triggers on Z/RZ).
             * [min] is the device's range minimum for an axis, null when
             * it has no such axis.
             */
            fun pick(min: (Int) -> Float?): AxisMap {
                fun has(a: Int) = min(a) != null
                val triggers = has(MotionEvent.AXIS_LTRIGGER) || has(MotionEvent.AXIS_RTRIGGER) ||
                    has(MotionEvent.AXIS_BRAKE) || has(MotionEvent.AXIS_GAS)
                if (triggers || !has(MotionEvent.AXIS_RX) || !has(MotionEvent.AXIS_RY)) return STANDARD
                fun axis(a: Int) = if (has(a)) intArrayOf(a) else IntArray(0)
                val centred = (min(MotionEvent.AXIS_Z) ?: 0f) < -0.5f || (min(MotionEvent.AXIS_RZ) ?: 0f) < -0.5f
                return AxisMap(
                    MotionEvent.AXIS_RX, MotionEvent.AXIS_RY,
                    axis(MotionEvent.AXIS_Z), axis(MotionEvent.AXIS_RZ), centred,
                )
            }
        }
    }

    /** One controller in a slot. Guarded by [lock]. */
    private class Pad(val deviceId: Int, val name: String, val alphabetic: Boolean, val axisMap: AxisMap) {
        var buttons = 0
        val axes = IntArray(PadLayout.AXES.size)
        var dpad = 0
        var hatX = 0
        var hatY = 0
        var lt = 0
        var rt = 0
        var l2 = false
        var r2 = false
        /** What Linux has seen: the last STATE or frame. */
        var sentButtons = 0
        val sentAxes = IntArray(PadLayout.AXES.size)
        val streams = ArrayList<Stream>()
    }

    private class Frame(val events: IntArray, val monoNs: Long)

    private val CLOSE = Any()

    private val lock = Any()
    private val pads = arrayOfNulls<Pad>(PadLayout.SLOTS)

    /** deviceId -> slot, or -1 for a device that is no controller. */
    private val known = HashMap<Int, Int>()

    /** Debug controllers' device ids count down from here. */
    private const val VIRTUAL_IDS = -1000
    private var nextVirtualId = VIRTUAL_IDS

    @Volatile private var started = false
    private var dir: File? = null
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "tawc-gamepad-io").apply { isDaemon = true } }

    /** Listen and follow hot plug. Idempotent; any thread. */
    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (started) return
            val uid = Process.myUid()
            val servers = ArrayList<LocalServerSocket>()
            try {
                for (i in 0 until PadLayout.SLOTS) servers += LocalServerSocket(PadLayout.socketName(uid, i))
            } catch (e: IOException) {
                Log.w(TAG, "gamepads: can't listen", e)
                servers.forEach { runCatching { it.close() } }
                return
            }
            val d = AppPaths.from(app).gamepadDir
            dir = d
            io.execute {
                d.mkdirs()
                d.listFiles()?.forEach { if (it.name.startsWith("event")) it.delete() }
            }
            started = true
            thread(name = "tawc-gamepad", isDaemon = true) { acceptLoop(servers.toTypedArray()) }
        }
        val im = app.getSystemService(InputManager::class.java) ?: return
        val main = Handler(Looper.getMainLooper())
        im.registerInputDeviceListener(this, main)
        main.post { for (id in InputDevice.getDeviceIds()) refresh(id) }
    }

    // ---- input ----

    /** A controller key; true when it was taken (don't pass it on). */
    fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (!started || !PadLayout.isPadKey(code)) return false
        val slot = slotFor(event.deviceId)
        if (slot < 0) return false
        synchronized(lock) {
            val pad = pads[slot] ?: return false
            if (PadLayout.isDpadKey(code) && pad.alphabetic) return false
            val down = when (event.action) {
                KeyEvent.ACTION_DOWN -> true
                KeyEvent.ACTION_UP -> false
                else -> return true
            }
            val bit = PadLayout.buttonBit(code)
            val dp = PadLayout.dpadBits(code)
            when {
                bit >= 0 -> pad.buttons = if (down) pad.buttons or (1 shl bit) else pad.buttons and (1 shl bit).inv()
                dp != 0 -> pad.dpad = if (down) pad.dpad or dp else pad.dpad and dp.inv()
                code == PadLayout.KEY_BUTTON_L2 -> pad.l2 = down
                code == PadLayout.KEY_BUTTON_R2 -> pad.r2 = down
            }
            publish(pad)
        }
        return true
    }

    /** Controller sticks, triggers and hats; true when taken. */
    fun onMotionEvent(event: MotionEvent): Boolean {
        if (!started || !event.isFromSource(InputDevice.SOURCE_JOYSTICK)) return false
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val slot = slotFor(event.deviceId)
        if (slot < 0) return false
        synchronized(lock) {
            val pad = pads[slot] ?: return false
            val m = pad.axisMap
            pad.axes[PadLayout.LX] = PadLayout.stick(event.getAxisValue(MotionEvent.AXIS_X))
            pad.axes[PadLayout.LY] = PadLayout.stick(event.getAxisValue(MotionEvent.AXIS_Y))
            pad.axes[PadLayout.RX] = PadLayout.stick(event.getAxisValue(m.rightX))
            pad.axes[PadLayout.RY] = PadLayout.stick(event.getAxisValue(m.rightY))
            pad.lt = trigger(event, m.leftTrigger, m.centredTriggers)
            pad.rt = trigger(event, m.rightTrigger, m.centredTriggers)
            pad.hatX = PadLayout.hat(event.getAxisValue(MotionEvent.AXIS_HAT_X))
            pad.hatY = PadLayout.hat(event.getAxisValue(MotionEvent.AXIS_HAT_Y))
            publish(pad)
        }
        return true
    }

    private fun trigger(event: MotionEvent, axes: IntArray, centred: Boolean): Int {
        var v = 0f
        for (a in axes) {
            val raw = event.getAxisValue(a)
            v = maxOf(v, if (centred) (raw + 1f) / 2f else raw)
        }
        return PadLayout.trigger(v)
    }

    /** Caller holds [lock]: fold the inputs into the axes and send what changed. */
    private fun publish(pad: Pad) {
        val axes = pad.axes.copyOf()
        axes[PadLayout.LT] = maxOf(pad.lt, if (pad.l2) 255 else 0)
        axes[PadLayout.RT] = maxOf(pad.rt, if (pad.r2) 255 else 0)
        fun held(bit: Int) = if ((pad.dpad and bit) != 0) 1 else 0
        val keyX = held(PadLayout.DPAD_RIGHT) - held(PadLayout.DPAD_LEFT)
        val keyY = held(PadLayout.DPAD_DOWN) - held(PadLayout.DPAD_UP)
        axes[PadLayout.HAT_X] = if (pad.hatX != 0) pad.hatX else keyX
        axes[PadLayout.HAT_Y] = if (pad.hatY != 0) pad.hatY else keyY
        val events = PadLayout.diff(pad.sentButtons, pad.sentAxes, pad.buttons, axes)
        pad.sentButtons = pad.buttons
        axes.copyInto(pad.sentAxes)
        if (events.isEmpty()) return
        val frame = Frame(events, System.nanoTime())
        for (s in pad.streams) s.offer(frame)
    }

    // ---- devices ----

    private fun isPad(d: InputDevice): Boolean {
        if (d.isVirtual) return false
        // A keyboard with a few gamepad keys is no controller.
        return d.supportsSource(InputDevice.SOURCE_JOYSTICK) ||
            (d.supportsSource(InputDevice.SOURCE_GAMEPAD) && d.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC)
    }

    /** The slot of [deviceId], assigning one to a new controller; -1 if none. */
    private fun slotFor(deviceId: Int): Int {
        synchronized(lock) { known[deviceId]?.let { return it } }
        refresh(deviceId)
        synchronized(lock) { return known[deviceId] ?: -1 }
    }

    /** Re-read one device: give it a slot, or take its slot away. */
    private fun refresh(deviceId: Int) {
        if (deviceId <= VIRTUAL_IDS) return
        val d = InputDevice.getDevice(deviceId)
        synchronized(lock) {
            val slot = known[deviceId] ?: -1
            if (d != null && isPad(d)) {
                if (slot >= 0) return
                val map = AxisMap.pick { d.getMotionRange(it, InputDevice.SOURCE_JOYSTICK)?.min }
                val s = assign(deviceId, d.name, d.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC, map)
                // All slots taken: not cached, so a freed slot is found later.
                if (s >= 0) known[deviceId] = s
            } else {
                if (slot >= 0) release(slot)
                if (d != null) known[deviceId] = -1 else known.remove(deviceId)
            }
        }
    }

    /** Caller holds [lock]. The new slot, or -1 when all are taken. */
    private fun assign(deviceId: Int, name: String, alphabetic: Boolean, map: AxisMap): Int {
        val slot = pads.indexOfFirst { it == null }
        if (slot < 0) return -1
        pads[slot] = Pad(deviceId, PadLayout.cleanName(name), alphabetic, map)
        Log.i(TAG, "gamepads: ${PadLayout.cleanName(name)} is event$slot")
        marker(slot, true)
        return slot
    }

    /** Caller holds [lock]. */
    private fun release(slot: Int) {
        val pad = pads[slot] ?: return
        pads[slot] = null
        known.remove(pad.deviceId)
        Log.i(TAG, "gamepads: event$slot unplugged")
        marker(slot, false)
        for (s in pad.streams.toList()) s.close()
        pad.streams.clear()
    }

    /** Markers follow the slots in order, off the caller's thread. */
    private fun marker(slot: Int, present: Boolean) {
        val d = dir ?: return
        io.execute {
            val f = File(d, "event$slot")
            try {
                if (present) RandomAccessFile(f, "rw").use { it.setLength(PadLayout.MARKER_SIZE) } else f.delete()
            } catch (e: IOException) {
                Log.w(TAG, "gamepads: marker $f", e)
            }
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) = refresh(deviceId)

    override fun onInputDeviceChanged(deviceId: Int) {
        synchronized(lock) { if (known[deviceId] == -1) known.remove(deviceId) }
        refresh(deviceId)
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        synchronized(lock) {
            val slot = known.remove(deviceId) ?: return
            if (slot >= 0) release(slot)
        }
    }

    // ---- debug hook (src/debug's `gamepad` action) ----

    /** A controller with no Android device behind it; its events carry the
     *  returned device id. Returns (deviceId, slot); slot -1 when full. */
    fun addVirtualForDev(name: String): Pair<Int, Int> = synchronized(lock) {
        val id = nextVirtualId--
        val slot = if (started) assign(id, name, false, AxisMap.STANDARD) else -1
        if (slot >= 0) known[id] = slot
        id to slot
    }

    fun removeVirtualForDev(deviceId: Int): Boolean = synchronized(lock) {
        val slot = known.remove(deviceId) ?: return false
        if (slot >= 0) release(slot)
        true
    }

    /** One line per slot, for tests. */
    fun describeForDev(): String = synchronized(lock) {
        (0 until PadLayout.SLOTS).joinToString("\n") { i ->
            val p = pads[i] ?: return@joinToString "event$i: none"
            "event$i: id=${p.deviceId} name=${p.name} buttons=0x${Integer.toHexString(p.sentButtons)} " +
                "axes=${p.sentAxes.joinToString(",")} streams=${p.streams.size}"
        }
    }

    // ---- broker ----

    private fun acceptLoop(servers: Array<LocalServerSocket>) {
        val fds = Array(servers.size) { i ->
            StructPollfd().apply {
                fd = servers[i].fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
        }
        while (true) {
            try {
                Os.poll(fds, -1)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                Log.w(TAG, "gamepads: broker stopped", e)
                return
            }
            for (i in fds.indices) {
                if ((fds[i].revents.toInt() and OsConstants.POLLIN) == 0) continue
                val conn = try {
                    servers[i].accept()
                } catch (_: IOException) {
                    continue
                }
                try {
                    hello(i, conn)
                } catch (_: IOException) {
                    closeQuietly(conn)
                }
            }
        }
    }

    /** One connection's HELLO: answer STATE, then keep an event stream. */
    private fun hello(slot: Int, conn: LocalSocket) {
        if (conn.peerCredentials.uid != Process.myUid()) {
            closeQuietly(conn)
            return
        }
        conn.soTimeout = HELLO_TIMEOUT_MS
        val raw = ByteArray(PadLayout.REQ_SIZE)
        DataInputStream(conn.inputStream).readFully(raw)
        val req = PadLayout.parseRequest(raw)
        if (req == null || req[1] != PadLayout.OP_HELLO) {
            closeQuietly(conn)
            return
        }
        conn.soTimeout = 0
        val state = synchronized(lock) {
            val pad = pads[slot] ?: return@synchronized PadLayout.state(false, 0, IntArray(PadLayout.AXES.size), "")
            val now = PadLayout.state(true, pad.sentButtons, pad.sentAxes, pad.name)
            if (req[3] == PadLayout.MODE_EVENTS) {
                pad.streams.removeAll { s -> s.peerGone().also { if (it) s.close() } }
                if (pad.streams.size < MAX_STREAMS) {
                    val s = Stream(conn, pad)
                    // Queued first, so no event can precede the state it follows.
                    s.offer(now)
                    pad.streams += s
                    thread(name = "tawc-gamepad-event$slot", isDaemon = true) { s.run() }
                    return
                }
            }
            now
        }
        conn.outputStream.write(state)
        closeQuietly(conn)
    }

    /** One `open()`: STATE, then frames, written by its own thread. */
    private class Stream(private val conn: LocalSocket, private val pad: Pad) {
        private val queue = ArrayBlockingQueue<Any>(QUEUE)
        private var clock = PadLayout.CLOCK_REALTIME

        /** Never blocks: a reader that falls behind gets SYN_DROPPED, as from evdev. */
        fun offer(item: Any) {
            if (queue.offer(item)) return
            queue.clear()
            queue.offer(Frame(intArrayOf(PadLayout.EV_SYN, PadLayout.SYN_DROPPED, 0), System.nanoTime()))
            queue.offer(item)
        }

        /** Unplug: the reader sees EOF and tawcroot's ioctls ENODEV at once. */
        fun close() {
            queue.clear()
            queue.offer(CLOSE)
            try {
                Os.shutdown(conn.fileDescriptor, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
            }
        }

        fun peerGone(): Boolean {
            val p = StructPollfd().apply { fd = conn.fileDescriptor }
            return try {
                Os.poll(arrayOf(p), 0) > 0 && (p.revents.toInt() and (OsConstants.POLLHUP or OsConstants.POLLERR)) != 0
            } catch (_: ErrnoException) {
                true
            }
        }

        fun run() {
            try {
                val out = conn.outputStream
                val input = conn.inputStream
                while (true) {
                    val item = queue.take()
                    if (item === CLOSE) break
                    readRequests(input)
                    out.write(if (item is Frame) PadLayout.encodeEvents(item.events, time(item.monoNs)) else item as ByteArray)
                }
            } catch (_: IOException) {
            } catch (_: InterruptedException) {
            } finally {
                synchronized(lock) { pad.streams.remove(this) }
                closeQuietly(conn)
            }
        }

        /** EVIOCSCLOCKID arrives as a CLOCK request; anything else the
         *  app wrote to the device is dropped. */
        private fun readRequests(input: java.io.InputStream) {
            val r = ByteArray(PadLayout.REQ_SIZE)
            while (input.available() >= PadLayout.REQ_SIZE) {
                if (input.read(r) != r.size) return
                val req = PadLayout.parseRequest(r) ?: continue
                if (req[1] == PadLayout.OP_CLOCK) clock = req[2]
            }
        }

        private fun time(monoNs: Long): Long = when (clock) {
            PadLayout.CLOCK_MONOTONIC -> monoNs
            PadLayout.CLOCK_BOOTTIME -> monoNs + SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            else -> monoNs + System.currentTimeMillis() * 1_000_000L - System.nanoTime()
        }
    }

    private fun closeQuietly(s: LocalSocket) {
        try {
            s.close()
        } catch (_: IOException) {
        }
    }
}
