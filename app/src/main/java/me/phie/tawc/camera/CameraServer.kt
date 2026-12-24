package me.phie.tawc.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.BuildConfig
import me.phie.tawc.Settings
import me.phie.tawc.compositor.NativeBridge
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * Serves cameras to tawcroot's virtual `/dev/video*` devices over
 * `share/camera.sock` (guest `/usr/share/tawc/camera.sock`). Protocol
 * and design: notes/camera.md.
 *
 * Device N is the Nth of: the first front camera, the first back
 * camera, external cameras; debug builds add a test pattern. They are
 * listed without the CAMERA permission too, which is asked for when an
 * app first streams ([PhoneCamera]). Runs while
 * [Settings.cameraEnabled] is on, independent of any guest: tawcroot
 * connects on each `open()`.
 */
object CameraServer {
    private const val TAG = "tawc"

    private const val MAGIC = 0x4d435754  // "TWCM"
    private const val OP_HELLO = 0
    private const val OP_START = 1
    private const val OP_CREDIT = 2
    private const val OP_STOP = 3
    private const val OP_BUFFERS = 4
    private const val KIND_FRAME = 1
    private const val KIND_STOPPED = 2
    private const val KIND_PLACED = 3

    /** From 2 on a client may send [OP_BUFFERS]. */
    private const val VERSION = 2
    private const val INFO_SIZE = 256
    private const val REQ_SIZE = 24
    private const val FRAME_HDR = 24
    private const val MAX_DIM = 4096
    private const val MAX_SIZES = 16
    private const val MAX_BUFS = 8

    /** Linux apps reopen every /dev/videoN several times per enumeration. */
    private const val LIST_TTL_MS = 2000L

    private val lock = Any()
    private var server: LocalServerSocket? = null
    // Owns the bound fd the server uses; its finalizer would close it.
    private var bound: LocalSocket? = null
    private var socketFile: File? = null
    private val sessions = Collections.synchronizedSet(HashSet<LocalSocket>())

    /** Start or stop to match [Settings.cameraEnabled]. */
    fun refresh(context: Context) {
        val enabled = Settings.cameraEnabled
        synchronized(lock) {
            if (enabled && server == null) start(context.applicationContext)
            else if (!enabled && server != null) stop()
        }
    }

    fun permitted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun start(context: Context) {
        val file = AppPaths.from(context).cameraSocket
        try {
            file.parentFile?.mkdirs()
            file.delete()
            val sock = LocalSocket(LocalSocket.SOCKET_STREAM)
            sock.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
            val srv = LocalServerSocket(sock.fileDescriptor)
            bound = sock
            server = srv
            socketFile = file
            thread(name = "tawc-camera-accept", isDaemon = true) { acceptLoop(context, srv) }
            Log.i(TAG, "camera: serving ${file.path}")
        } catch (e: IOException) {
            Log.w(TAG, "camera: can't listen on ${file.path}", e)
        }
    }

    private fun stop() {
        val srv = server ?: return
        server = null
        // close() alone doesn't wake a blocked accept().
        try {
            Os.shutdown(srv.fileDescriptor, OsConstants.SHUT_RDWR)
        } catch (_: Exception) {
        }
        try {
            srv.close()
            bound?.close()
        } catch (_: IOException) {
        }
        bound = null
        socketFile?.delete()
        socketFile = null
        synchronized(sessions) { sessions.forEach { closeQuietly(it) } }
        Log.i(TAG, "camera: stopped")
    }

    private fun acceptLoop(context: Context, srv: LocalServerSocket) {
        while (true) {
            val conn = try {
                srv.accept()
            } catch (_: IOException) {
                break
            }
            val uid = try {
                conn.peerCredentials.uid
            } catch (_: IOException) {
                -1
            }
            if (uid != Process.myUid()) {
                closeQuietly(conn)
                continue
            }
            sessions.add(conn)
            thread(name = "tawc-camera", isDaemon = true) {
                try {
                    Session(context, conn).run()
                } finally {
                    sessions.remove(conn)
                    closeQuietly(conn)
                }
            }
        }
    }

    private fun closeQuietly(s: LocalSocket) {
        try {
            s.shutdownInput()
        } catch (_: IOException) {
        }
        try {
            s.close()
        } catch (_: IOException) {
        }
    }

    // ---- devices ----

    private var listedAt = 0L
    private var listed: List<CameraSource> = emptyList()
    private val phoneCameras = HashMap<String, PhoneCamera>()
    private val testPattern by lazy { TestPatternSource() }

    @Synchronized
    private fun devices(context: Context): List<CameraSource> {
        val now = SystemClock.elapsedRealtime()
        if (listedAt != 0L && now - listedAt < LIST_TTL_MS) return listed
        val list = ArrayList<CameraSource>()
        try {
            val m = context.getSystemService(CameraManager::class.java)
            val ids = m.cameraIdList.toList()
            val facing = ids.associateWith {
                runCatching { m.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) }.getOrNull()
            }
            val order = listOfNotNull(
                ids.firstOrNull { facing[it] == CameraCharacteristics.LENS_FACING_FRONT },
                ids.firstOrNull { facing[it] == CameraCharacteristics.LENS_FACING_BACK },
            ) + ids.filter { facing[it] == CameraCharacteristics.LENS_FACING_EXTERNAL }
            for (id in order) {
                val cam = phoneCameras[id] ?: PhoneCamera.create(context, m, id)?.also { phoneCameras[id] = it }
                if (cam != null) list += cam
            }
        } catch (e: Exception) {
            Log.w(TAG, "camera: listing cameras failed", e)
        }
        if (BuildConfig.DEBUG) list += testPattern
        listed = list
        listedAt = now
        return list
    }

    // ---- one connection ----

    /** The frame buffers of a Linux program (a memfd), mapped here. */
    private class Buffers(private val map: ByteBuffer, count: Int, val stride: Int) {
        private val each = List(count) { i ->
            map.duplicate().apply { limit((i + 1) * stride).position(i * stride) }.slice()
        }

        operator fun contains(index: Int) = index in each.indices

        /** Buffer [index], to be written from its start. */
        operator fun get(index: Int): ByteBuffer = each[index].apply { clear() }

        /** Nobody may write into a buffer after this. */
        fun close() = NativeBridge.nativeCameraUnmap(map)
    }

    /**
     * One `open()` of a `/dev/videoN`. This thread reads requests; the
     * camera's own thread calls [Stream.send]. All socket writes happen
     * under [lock], so a STOPPED never lands inside a frame.
     */
    private class Session(private val context: Context, private val conn: LocalSocket) {
        private val input = DataInputStream(conn.inputStream)
        private val out = conn.outputStream
        private val lock = ReentrantLock()
        private var source: CameraSource? = null
        private var stream: Live? = null
        private var buffers: Buffers? = null
        private var closed = false

        fun run() {
            try {
                val hello = readReq() ?: return
                if (hello[0] != OP_HELLO || hello[1] != MAGIC) return
                val src = devices(context).getOrNull(hello[3])
                writeInfo(src)
                if (src == null) return
                source = src
                while (true) {
                    val r = readReq() ?: break
                    lock.withLock { handle(r) }
                }
            } catch (_: IOException) {
            } finally {
                lock.withLock {
                    closed = true
                    endStream()
                    dropBuffers()
                }
            }
        }

        /** Caller holds [lock]. */
        private fun endStream() {
            val s = stream ?: return
            stream = null
            s.live = false
            source?.stop(s)
        }

        /** Caller holds [lock], with no stream live: only that writes into them. */
        private fun dropBuffers() {
            buffers?.close()
            buffers = null
        }

        /** The buffers whose memfd came with the last request, or null: then frames go over the socket. */
        private fun takeBuffers(count: Int, stride: Int): Buffers? {
            val fds = conn.ancillaryFileDescriptors ?: return null
            try {
                if (count !in 1..MAX_BUFS || stride !in 1..MAX_DIM * MAX_DIM * 3 / 2) return null
                val map = ParcelFileDescriptor.dup(fds[0]).use { NativeBridge.nativeCameraMap(it.fd, count * stride) }
                return map?.let { Buffers(it, count, stride) }
            } catch (_: IOException) {
                return null
            } finally {
                for (fd in fds) runCatching { Os.close(fd) }
            }
        }

        private fun handle(r: IntArray) {
            when (r[0]) {
                OP_START -> {
                    val w = r[1]
                    val h = r[2]
                    if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM || (w or h) and 1 != 0) {
                        throw IOException("bad size ${w}x$h")
                    }
                    endStream()
                    val s = Live(w, h, r[4].coerceIn(1, 60), r[5], buffers?.takeIf { it.stride >= w * h * 3 / 2 })
                    stream = s
                    source?.start(s)
                }
                OP_CREDIT -> stream?.credit(r[1], r[2])
                OP_BUFFERS -> {
                    endStream()
                    dropBuffers()
                    buffers = takeBuffers(r[1], r[2])
                }
                OP_STOP -> {
                    endStream()
                    dropBuffers()
                    writeHeader(KIND_STOPPED, 0, 0, 0L)
                }
            }
        }

        /** The current START..STOP. Its fields are guarded by [lock]. */
        private inner class Live(
            override val width: Int,
            override val height: Int,
            override val fps: Int,
            private var credits: Int,
            private val buffers: Buffers?,
        ) : Stream {
            var live = true
            private val size = width * height * 3 / 2
            /** The program's free buffers, in the order it wants them filled. */
            private val free = ArrayDeque<Int>()
            /** For frames that go over the socket. */
            private var own: ByteBuffer? = null
            private val pace = Pace(fps)

            /** With room for a whole frame in the socket, so writer and reader don't take turns for each piece. */
            private fun ownBuffer(): ByteBuffer {
                conn.sendBufferSize = 2 * size
                return ByteBuffer.allocateDirect(size)
            }

            fun credit(n: Int, index: Int) {
                credits += n
                if (buffers == null) return
                if (index !in buffers) throw IOException("no buffer $index")
                free.addLast(index)
            }

            override fun wants(nowNs: Long): Boolean = lock.withLock {
                live && !closed && credits > 0 && pace.wants(nowNs)
            }

            override fun send(nowNs: Long, paint: (ByteBuffer) -> Unit) {
                lock.withLock {
                    if (!live || closed || credits <= 0) return
                    credits--
                    pace.took(nowNs)
                    try {
                        val index = free.removeFirstOrNull()
                        if (buffers != null && index != null) {
                            paint(buffers[index])
                            writeHeader(KIND_PLACED, size, index, nowNs)
                        } else {
                            val f = own ?: ownBuffer().also { own = it }
                            f.clear()
                            paint(f)
                            writeHeader(KIND_FRAME, size, 0, nowNs)
                            writeAll(f)
                        }
                    } catch (_: IOException) {
                        // The client is gone: end the reader too.
                        closed = true
                        try {
                            conn.shutdownInput()
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        }

        /** Direct for the native conversion; Android's have an array behind them. */
        private fun writeAll(f: ByteBuffer) {
            f.clear()
            if (f.hasArray()) out.write(f.array(), f.arrayOffset(), f.capacity())
            else out.write(ByteArray(f.capacity()).also { f.get(it) })
        }

        /** One 24-byte request as six ints, or null at EOF. */
        private fun readReq(): IntArray? {
            val b = ByteArray(REQ_SIZE)
            try {
                input.readFully(b)
            } catch (_: EOFException) {
                return null
            }
            val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            return IntArray(6) { bb.int }
        }

        private fun writeInfo(src: CameraSource?) {
            val b = ByteBuffer.allocate(INFO_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(MAGIC)
            b.putInt(if (src != null) 0 else 1)
            b.put((src?.card ?: "").toByteArray(Charsets.UTF_8).copyOf(31).copyOf(32))
            val sizes = src?.sizes.orEmpty().take(MAX_SIZES)
            b.putInt(sizes.size)
            for (i in 0 until MAX_SIZES) {
                val s = sizes.getOrNull(i)
                for (k in 0 until 3) b.putInt(s?.get(k) ?: 0)
            }
            b.putInt(VERSION)
            out.write(b.array())
        }

        private fun writeHeader(kind: Int, length: Int, index: Int, ts: Long) {
            val b = ByteBuffer.allocate(FRAME_HDR).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(kind).putInt(length).putInt(index).putInt(0).putLong(ts)
            out.write(b.array())
        }
    }
}
