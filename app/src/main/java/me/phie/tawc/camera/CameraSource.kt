package me.phie.tawc.camera

import java.nio.ByteBuffer

/** One camera as [CameraServer] offers it to Linux (`/dev/videoN`). */
internal interface CameraSource {
    /** The V4L2 card name Linux apps show. */
    val card: String

    /** Offered sizes as width, height, max fps; the first is the default. */
    val sizes: List<IntArray>

    /** Start feeding [stream]. Returns at once; frames come from the source's own thread. */
    fun start(stream: Stream)

    /** Stop feeding [stream]. Safe for a stream that never started. */
    fun stop(stream: Stream)
}

/** One START..STOP of a Linux client: I420 frames of a fixed size. */
internal interface Stream {
    val width: Int
    val height: Int
    val fps: Int

    /** The client has a free buffer and the frame rate allows a frame at [nowNs]. */
    fun wants(nowNs: Long): Boolean

    /**
     * Hand over one frame: [paint] writes it (width * height * 3 / 2
     * bytes) into the buffer it gets, usually the Linux program's own,
     * and doesn't keep that. Not called if no frame is wanted any more.
     */
    fun send(nowNs: Long, paint: (ByteBuffer) -> Unit)
}
