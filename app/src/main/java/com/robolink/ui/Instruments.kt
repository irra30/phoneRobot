package com.robolink.ui

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.robolink.ground.GroundUi
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import org.osmdroid.views.overlay.Polyline
import java.io.File
import kotlin.math.min

/** Artificial horizon. */
@Composable
fun AttitudeIndicator(rollDeg: Float, pitchDeg: Float, size: Dp = 130.dp) {
    Canvas(Modifier.size(size).clip(CircleShape).border(2.dp, Color.White, CircleShape)) {
        val w = this.size.width
        val h = this.size.height
        val pxPerDeg = h / 60f
        rotate(-rollDeg, center) {
            val y = center.y + pitchDeg * pxPerDeg
            drawRect(Color(0xFF3A8DDE), Offset(-w, y - 3 * h), Size(3 * w, 3 * h))
            drawRect(Color(0xFF8B5A2B), Offset(-w, y), Size(3 * w, 3 * h))
            drawLine(Color.White, Offset(-w, y), Offset(2 * w, y), 3f)
            for (d in listOf(-20, -10, 10, 20)) {
                val ly = y - d * pxPerDeg
                val half = if (d % 20 == 0) w * 0.2f else w * 0.12f
                drawLine(Color.White, Offset(center.x - half, ly), Offset(center.x + half, ly), 2f)
            }
        }
        val yellow = Color(0xFFFFD600)
        drawLine(yellow, Offset(w * 0.18f, center.y), Offset(w * 0.4f, center.y), 6f)
        drawLine(yellow, Offset(w * 0.6f, center.y), Offset(w * 0.82f, center.y), 6f)
        drawCircle(yellow, 5f, center)
    }
}

/** Decoded video on a TextureView, scaled to fit and rotated by [rotation] degrees. */
@Composable
fun VideoView(onSurface: (Surface?) -> Unit, videoW: Int, videoH: Int, rotation: Int, modifier: Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    var surface: Surface? = null
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        surface = Surface(st)
                        onSurface(surface)
                        fit()
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fit()
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onSurface(null)
                        surface?.release(); surface = null
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> (v as TextureView).fit() }
            }
        },
        update = { tv ->
            tv.tag = intArrayOf(videoW, videoH, rotation)
            tv.fit()
        },
    )
}

private fun TextureView.fit() {
    val p = tag as? IntArray ?: return
    val w = width.toFloat(); val h = height.toFloat()
    val vw = p[0].toFloat(); val vh = p[1].toFloat(); val r = p[2]
    if (w <= 0 || h <= 0 || vw <= 0 || vh <= 0) return
    val (cw, ch) = if (r % 180 == 0) vw to vh else vh to vw
    val scale = min(w / cw, h / ch)
    val m = Matrix()
    m.setScale(vw / w, vh / h)          // undo the default stretch -> natural size at origin
    m.postTranslate(-vw / 2, -vh / 2)
    m.postRotate(r.toFloat())
    m.postScale(scale, scale)
    m.postTranslate(w / 2, h / 2)
    setTransform(m)
}

/** Vehicle arrow + phone dot on the map. */
class VehicleOverlay : Overlay() {
    var vehicle: GeoPoint? = null
    var heading = 0f
    var phone: GeoPoint? = null
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF3D00.toInt(); style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f }
    private val phonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2979FF.toInt(); style = Paint.Style.FILL }
    private val pt = Point()

    override fun draw(c: Canvas, map: MapView, shadow: Boolean) {
        if (shadow) return
        val pj = map.projection
        phone?.let {
            pj.toPixels(it, pt)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 11f, phonePaint)
            c.drawCircle(pt.x.toFloat(), pt.y.toFloat(), 11f, stroke)
        }
        vehicle?.let {
            pj.toPixels(it, pt)
            val x = pt.x.toFloat(); val y = pt.y.toFloat()
            val path = Path().apply {
                moveTo(x, y - 34); lineTo(x + 22, y + 24); lineTo(x, y + 12); lineTo(x - 22, y + 24); close()
            }
            c.save()
            c.rotate(heading, x, y)
            c.drawPath(path, fill)
            c.drawPath(path, stroke)
            c.restore()
        }
    }
}

@Composable
fun MapPanel(ui: GroundUi, track: List<GeoPoint>, follow: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val overlay = remember { VehicleOverlay() }
    val line = remember {
        Polyline().apply { outlinePaint.color = 0xFFFF00FF.toInt(); outlinePaint.strokeWidth = 6f }
    }
    var centered by remember { mutableStateOf(false) }
    var lastTrack by remember { mutableIntStateOf(-1) }
    AndroidView(
        modifier = modifier,
        factory = {
            Configuration.getInstance().apply {
                userAgentValue = ctx.packageName
                osmdroidBasePath = File(ctx.filesDir, "osmdroid")
                osmdroidTileCache = File(ctx.filesDir, "osmdroid/tiles")
            }
            MapView(ctx).apply {
                setTileSource(TileSourceFactory.MAPNIK)
                setMultiTouchControls(true)
                zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
                controller.setZoom(17.0)
                overlays.add(line)
                overlays.add(overlay)
                onResume()
            }
        },
        onRelease = { it.onDetach() },
        update = { map ->
            val v = ui.v
            val p = ui.phone
            overlay.vehicle = if (v.hasPosition) GeoPoint(v.lat, v.lon) else null
            overlay.heading = v.heading.toFloat()
            overlay.phone = if (p != null && p.hasFix) GeoPoint(p.lat, p.lon) else null
            if (ui.trackVersion != lastTrack) {
                line.setPoints(track)
                lastTrack = ui.trackVersion
            }
            val target = overlay.vehicle ?: overlay.phone
            if (target != null && (follow || !centered)) {
                map.controller.setCenter(target)
                centered = true
            }
            map.invalidate()
        },
    )
}
