package org.example.voicepitchlooper

import android.content.Context
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Fit the whole frame into the existing staff viewport, without cropping or distortion. */
internal fun staffGameBgaFit(viewWidth: Int, viewHeight: Int, videoWidth: Int, videoHeight: Int): Pair<Int, Int> {
    if (viewWidth <= 0 || viewHeight <= 0) return 0 to 0
    if (videoWidth <= 0 || videoHeight <= 0) return viewWidth to viewHeight
    val scale = minOf(viewWidth.toDouble() / videoWidth, viewHeight.toDouble() / videoHeight)
    return (videoWidth * scale).roundToInt().coerceIn(1, viewWidth) to
        (videoHeight * scale).roundToInt().coerceIn(1, viewHeight)
}

/** GPU-backed video only. Its size never participates in staff viewport sizing. */
internal class StaffGameBgaView(context: Context, backgroundColor: Int) : FrameLayout(context) {
    private val texture = TextureView(context)
    private var requested: StaffGameBgmFile? = null
    private var pending: StaffVideoPreparation? = null

    fun prepareVideo(file: StaffGameBgmFile?) {
        requested = file
        if (file != null && pending?.uri == file.uri) return
        pending?.discard()
        pending = null
        if (file == null) return
        val surface = acquireSurface() ?: return
        pending = StaffVideoPreparation(context.applicationContext, file.uri, surface)
    }

    fun takeVideo(file: StaffGameBgmFile?): StaffVideoPreparation? {
        val ticket = pending
        pending = null
        requested = null
        if (file != null && ticket?.uri == file.uri) return ticket
        ticket?.discard()
        return null
    }

    private var fileKey: String? = null
    private var videoWidth = 0
    private var videoHeight = 0
    var frameReady = false
        private set
    init {
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: android.graphics.SurfaceTexture, w: Int, h: Int) {
                prepareVideo(requested)
            }
            override fun onSurfaceTextureDestroyed(s: android.graphics.SurfaceTexture): Boolean {
                pending?.discard()
                pending = null
                return true
            }
            override fun onSurfaceTextureSizeChanged(s: android.graphics.SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureUpdated(s: android.graphics.SurfaceTexture) {}
        }
        setBackgroundColor(backgroundColor)
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = View.GONE
        isClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    fun configure(bgm: StaffGameBgm?) {
        val video = bgm?.file?.takeIf { it.isVideo }
        if (video?.key != fileKey) {
            fileKey = video?.key
            frameReady = false
            videoWidth = video?.videoWidth ?: 0
            videoHeight = video?.videoHeight ?: 0
            requestLayout()
        }
        val transparency = bgm?.bgaTransparency?.coerceIn(0, 100) ?: 100
        texture.alpha = 1f - transparency / 100f
        visibility = if (video != null && transparency < 100) View.VISIBLE else View.GONE
        if (visibility != View.VISIBLE) frameReady = false
    }
    fun updateUnknownSize(width: Int, height: Int) {
        // Metadata already accounts for rotation; use player size only as fallback.
        if (videoWidth > 0 && videoHeight > 0 || width <= 0 || height <= 0) return
        videoWidth = width
        videoHeight = height
        requestLayout()
    }
    fun updateFrameReady(ready: Boolean) {
        frameReady = ready && visibility == View.VISIBLE
        invalidate()
        (parent as? View)?.invalidate()
    }
    fun acquireSurface(): Surface? {
        if (visibility != View.VISIBLE || !texture.isAvailable) return null
        val target = texture.surfaceTexture ?: return null
        return Surface(target)
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // First pass (wrap-content parent): request zero for non-exact dimensions.
        // GameScoreViewport supplies exact dimensions once the staff is measured.
        val w = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY)
            MeasureSpec.getSize(widthMeasureSpec) else 0
        val h = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY)
            MeasureSpec.getSize(heightMeasureSpec) else 0
        setMeasuredDimension(w, h)
        val (tw, th) = staffGameBgaFit(w, h, videoWidth, videoHeight)
        texture.measure(MeasureSpec.makeMeasureSpec(tw, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(th, MeasureSpec.EXACTLY))
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val tw = texture.measuredWidth
        val th = texture.measuredHeight
        val x = (width - tw) / 2
        val y = (height - th) / 2
        texture.layout(x, y, x + tw, y + th)
    }
}
