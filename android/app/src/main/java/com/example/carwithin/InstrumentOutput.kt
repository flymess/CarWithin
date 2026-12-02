package com.example.carwithin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF

internal enum class InstrumentModel(val title: String, val profile: StreamProfile) {
    NINEBOT_FIVE("九号 5 寸", StreamProfile.defaults()),
    NINEBOT_SEVEN("九号 7 寸（实验）", StreamProfile.sevenInch()),
    TAILING("台铃 4.3 寸", StreamProfile.tailing43()),
    ZEEHO("极核 6.2 寸", StreamProfile.zeeho62()),
    NINEBOT_JPEG("九号 4.3 寸（实验）", StreamProfile.jpeg43()),
    VOGE_250RR("无极 250RR", StreamProfile.voge250rr()),
    VOGE_250RR_DIAG("无极 250RR（诊断）", StreamProfile.voge250rrDiag());

    fun matches(name: String?) = when (this) {
        NINEBOT_SEVEN -> name?.matches(Regex("DIRECT-[A-Za-z0-9]{8}")) == true
        TAILING -> DeviceCatalog.tailingCandidate(name)
        ZEEHO -> DeviceCatalog.zeehoCandidate(name)
        VOGE_250RR, VOGE_250RR_DIAG -> DeviceCatalog.vogeCandidate(name)
        else -> DeviceCatalog.ninebotCandidate(name)
    }
}

/**
 * The decoder owns its input bitmap and reuses it across frames (H264Decoder contract:
 * draw or copy synchronously), so a full copy into a reused ARGB buffer is required;
 * the copy is one drawBitmap into an already-allocated double buffer and the Canvas is
 * cached here as well (v9), so per-frame allocations are gone.
 */
internal class VideoPreview {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var bitmap: Bitmap? = null
    private var canvas: Canvas? = null
    private var serial = 0L

    @Synchronized
    fun update(frame: Bitmap) {
        val previous = bitmap
        val target = if (previous?.width == frame.width && previous.height == frame.height) {
            previous
        } else {
            previous?.recycle()
            Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also {
                bitmap = it
                canvas = Canvas(it)
            }
        }
        val surface = canvas ?: Canvas(target).also { canvas = it }
        surface.drawBitmap(frame, 0f, 0f, paint)
        serial++
    }

    @Synchronized
    fun clear() {
        bitmap?.recycle()
        bitmap = null
        canvas = null
        serial++
    }

    fun source(profile: StreamProfile): MirrorSession.FrameSource = object : MirrorSession.FrameSource {
        private var drawn = -1L
        private var fresh = false
        private var updates = 0L
        private val area = RectF()
        private val crop = Rect()
        @Volatile private var canvasWidth = 0
        @Volatile private var canvasHeight = 0
        @Volatile private var scaleMode: StreamProfile.Scale = profile.scale()
        @Volatile private var hasCrop = false

        /**
         * The encoder canvas is only known after the dashboard has been negotiated, so the
         * picture is scaled against the numbers handed over here instead of the profile
         * placeholder. Drawing against the placeholder cropped and magnified the picture.
         */
        override fun setOutputGeometry(
            canvasWidth: Int,
            canvasHeight: Int,
            scale: StreamProfile.Scale,
            cropLeft: Int,
            cropTop: Int,
            cropRight: Int,
            cropBottom: Int,
        ) {
            this.canvasWidth = canvasWidth
            this.canvasHeight = canvasHeight
            this.scaleMode = scale
            hasCrop = cropRight > cropLeft && cropBottom > cropTop
            if (hasCrop) crop.set(cropLeft, cropTop, cropRight, cropBottom)
        }

        override fun sourceWidth(): Int = synchronized(this@VideoPreview) { bitmap?.width ?: 0 }
        override fun sourceHeight(): Int = synchronized(this@VideoPreview) { bitmap?.height ?: 0 }

        override fun draw(canvas: Canvas, paint: Paint, frame: Int): Boolean = synchronized(this@VideoPreview) {
            val picture = bitmap ?: return@synchronized false
            if (drawn != serial) {
                val cw = if (canvasWidth > 0) canvasWidth else canvas.width
                val ch = if (canvasHeight > 0) canvasHeight else canvas.height
                val region = if (hasCrop && crop.right <= picture.width && crop.bottom <= picture.height) crop else null
                val sw = region?.width() ?: picture.width
                val sh = region?.height() ?: picture.height
                val bounds = StreamProfile.rect(cw, ch, sw, sh, scaleMode)
                area.set(bounds[0], bounds[1], bounds[2], bounds[3])
                canvas.drawColor(Color.BLACK)
                if (region != null) canvas.drawBitmap(picture, region, area, this@VideoPreview.paint)
                else canvas.drawBitmap(picture, null, area, this@VideoPreview.paint)
                drawn = serial
                fresh = true
                updates++
            }
            true
        }

        override fun hasFreshFrame(): Boolean = synchronized(this@VideoPreview) {
            bitmap != null && (drawn != serial || fresh)
        }
        override fun freshFrame() = fresh
        override fun freshFrames() = updates
        override fun submitted() { fresh = false }
    }
}

internal class InstrumentOutput(
    context: Context,
    route: P2pController.Route?,
    profile: StreamProfile,
    preview: VideoPreview?,
    onStatus: (String) -> Unit,
    onLog: (String) -> Unit,
    onFinished: () -> Unit,
) {
    private val session = MirrorSession(context, route, null, false, profile, preview?.source(profile), object : MirrorSession.Listener {
        override fun log(message: String) {
            if (!message.startsWith("FPS：") && !message.startsWith("手机耗时") &&
                !message.startsWith("新来源帧") && !message.startsWith("封包/发送") &&
                !message.startsWith("节奏：") && !message.startsWith("RTCP #") &&
                !message.startsWith("KCP待确认")) onLog(message)
        }
        override fun stats(message: String) = onStatus(message)
        override fun finished() = onFinished()
    })

    fun run() = session.run()
    fun stop() = session.stop()

    companion object {
        const val WIDTH = 848
        const val HEIGHT = 480
        const val FPS = 20
    }
}
