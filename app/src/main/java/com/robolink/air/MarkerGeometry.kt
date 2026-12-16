package com.robolink.air

import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.sqrt

/** Pinhole camera of one analysis image, in its pixels. */
data class Intrinsics(val fx: Float, val fy: Float, val cx: Float, val cy: Float)

/** Where the marker is, as LANDING_TARGET wants it (radians, metres). */
data class MarkerTarget(
    val angleX: Float, val angleY: Float, val distance: Float, val sizeX: Float, val sizeY: Float,
)

object MarkerGeometry {
    /**
     * Focal length / principal point of an output stream of [outW]x[outH] taken from a sensor whose
     * active array is [activeW]x[activeH] px with focal length [focalPx] (in active-array pixels), at
     * [zoom]. The camera crops the zoomed region to the output's aspect ratio around the centre.
     */
    fun intrinsics(activeW: Float, activeH: Float, focalPxX: Float, focalPxY: Float, zoom: Float, outW: Int, outH: Int): Intrinsics {
        val z = if (zoom > 0f) zoom else 1f
        val cw = activeW / z
        val ch = activeH / z
        val scale = if (outW.toFloat() / outH > cw / ch) outW / cw else outH / ch
        return Intrinsics(focalPxX * scale, focalPxY * scale, outW / 2f, outH / 2f)
    }

    /** Image direction (normalised, x right, y down) rotated clockwise by [rotation] degrees. */
    fun rotate(x: Float, y: Float, rotation: Int): Pair<Float, Float> = when (((rotation % 360) + 360) % 360) {
        90 -> Pair(-y, x)
        180 -> Pair(-x, -y)
        270 -> Pair(y, -x)
        else -> Pair(x, y)
    }

    /**
     * [corners]: the marker's 4 corners x0,y0..x3,y3 in image pixels (any order around the square).
     * [rotation]: clockwise rotation that puts the vehicle's nose at the top of the image.
     * [sizeM]: printed marker side (black border included), 0 = unknown distance.
     */
    fun solve(corners: FloatArray, k: Intrinsics, rotation: Int, sizeM: Float): MarkerTarget {
        val nx = FloatArray(4) { (corners[it * 2] - k.cx) / k.fx }
        val ny = FloatArray(4) { (corners[it * 2 + 1] - k.cy) / k.fy }
        // centre = where the diagonals cross (true centre under perspective); fall back to the mean
        val (cx, cy) = diagonalCross(nx, ny) ?: Pair(nx.average().toFloat(), ny.average().toFloat())
        var side = 0f
        for (i in 0 until 4) { val j = (i + 1) % 4; side += hypot(nx[j] - nx[i], ny[j] - ny[i]) }
        side /= 4f
        val (rx, ry) = rotate(cx, cy, rotation)
        // side ≈ size / depth for a marker facing the camera; distance along the line of sight
        val dist = if (sizeM > 0f && side > 1e-6f) sizeM / side * sqrt(1f + rx * rx + ry * ry) else 0f
        val rot = Array(4) { rotate(nx[it], ny[it], rotation) }
        val sx = rot.maxOf { it.first } - rot.minOf { it.first }
        val sy = rot.maxOf { it.second } - rot.minOf { it.second }
        return MarkerTarget(atan(rx), atan(ry), dist, atan(sx), atan(sy))
    }

    private fun diagonalCross(x: FloatArray, y: FloatArray): Pair<Float, Float>? {
        // line 0->2 and line 1->3
        val d1x = x[2] - x[0]; val d1y = y[2] - y[0]
        val d2x = x[3] - x[1]; val d2y = y[3] - y[1]
        val den = d1x * d2y - d1y * d2x
        if (kotlin.math.abs(den) < 1e-9f) return null
        val t = ((x[1] - x[0]) * d2y - (y[1] - y[0]) * d2x) / den
        if (t < 0f || t > 1f) return null
        return Pair(x[0] + t * d1x, y[0] + t * d1y)
    }
}
