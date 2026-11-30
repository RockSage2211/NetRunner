package com.livechase.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.TilesOverlay
import kotlin.math.abs
import kotlin.math.hypot

/** Esri World Street Map tiles – free, no API key. */
private val EsriStreet = object : OnlineTileSourceBase(
    "EsriWorldStreet", 0, 19, 256, ".png",
    arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/")
) {
    override fun getTileURLString(pMapTileIndex: Long): String =
        baseUrl + MapTileIndex.getZoom(pMapTileIndex) + "/" +
            MapTileIndex.getY(pMapTileIndex) + "/" + MapTileIndex.getX(pMapTileIndex)
}

class MapHolder(private val ctx: Context, private val vm: GameViewModel) {

    val map = MapView(ctx)

    private val density = ctx.resources.displayMetrics.density
    private val trail = Polyline()
    private val finishLine = Polyline()
    private val userM = Marker(map)
    private val chaserM = Marker(map)
    private val finishM = Marker(map)

    private var lastTrail: List<GeoPoint>? = null
    private var lastRecenter = -1
    private var lastFit = 0
    private var centered = false

    init {
        map.setTileSource(EsriStreet)
        map.setMultiTouchControls(true)
        map.zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
        map.isTilesScaledToDpi = true
        map.minZoomLevel = 3.0
        map.maxZoomLevel = 20.0
        // dark-mode map
        map.overlayManager.tilesOverlay.setColorFilter(TilesOverlay.INVERT_COLORS)
        map.controller.setZoom(16.0)
        map.controller.setCenter(GeoPoint(34.6953, 33.0827))

        trail.outlinePaint.apply {
            color = 0xFFA5C8FF.toInt(); strokeWidth = 5f * density
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        finishLine.outlinePaint.apply {
            color = 0xFF8BD99B.toInt(); strokeWidth = 2.5f * density
            pathEffect = DashPathEffect(floatArrayOf(18f, 16f), 0f)
        }
        map.overlays.add(finishLine)
        map.overlays.add(trail)

        listOf(userM, chaserM, finishM).forEach { it.setInfoWindow(null); it.isEnabled = false }
        userM.icon = dot(0xFFA5C8FF.toInt())
        chaserM.icon = dot(0xFFFF8A80.toInt())
        userM.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        chaserM.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        finishM.icon = flag()
        finishM.setAnchor(0.12f, Marker.ANCHOR_BOTTOM)
        map.overlays.add(finishM)
        map.overlays.add(chaserM)
        map.overlays.add(userM)
        map.overlays.add(MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean = vm.onMapTap(p)
            override fun longPressHelper(p: GeoPoint): Boolean = false
        }))

        var dx = 0f
        var dy = 0f
        map.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.x; dy = e.y }
                MotionEvent.ACTION_MOVE ->
                    if (e.pointerCount == 1 && hypot(e.x - dx, e.y - dy) > 40f * density / 2) vm.onUserPanned()
            }
            false
        }
    }

    fun sync(ui: UiState) {
        val user = ui.user
        if (user != null) {
            userM.position = user; userM.isEnabled = true
            if (!centered) {
                centered = true
                map.controller.setZoom(18.0)
                map.controller.setCenter(user)
            }
        } else userM.isEnabled = false

        val chaser = ui.chaser
        if (chaser != null) { chaserM.position = chaser; chaserM.isEnabled = true } else chaserM.isEnabled = false

        val fin = ui.finish
        if (fin != null) { finishM.position = fin; finishM.isEnabled = true } else finishM.isEnabled = false
        if (fin != null && user != null && ui.phase != Phase.ENDED) finishLine.setPoints(listOf(user, fin))
        else finishLine.setPoints(emptyList())

        if (ui.trail !== lastTrail) { trail.setPoints(ui.trail); lastTrail = ui.trail }

        // follow + heading-up rotation
        val targetRot = if (ui.follow) -ui.bearing else 0f
        if (abs(map.mapOrientation - targetRot) > 0.5f) map.mapOrientation = targetRot
        if (ui.follow && user != null) map.controller.animateTo(user)

        if (ui.recenterTick != lastRecenter) {
            lastRecenter = ui.recenterTick
            if (user != null) {
                if (map.zoomLevelDouble < 17.0) map.controller.setZoom(18.0)
                map.controller.setCenter(user)
            }
        }
        if (ui.fitTick != lastFit) {
            lastFit = ui.fitTick
            if (ui.trail.size > 1) map.zoomToBoundingBox(BoundingBox.fromGeoPoints(ui.trail), true, (80 * density).toInt())
        }
        map.invalidate()
    }

    private fun dot(color: Int): Drawable {
        val size = (26 * density).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE; c.drawCircle(size / 2f, size / 2f, size / 2f, p)
        p.color = color; c.drawCircle(size / 2f, size / 2f, size / 2f - 3 * density, p)
        return BitmapDrawable(ctx.resources, bmp)
    }

    private fun flag(): Drawable {
        val w = (44 * density).toInt()
        val h = (48 * density).toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val poleX = 5 * density
        p.color = Color.WHITE
        c.drawRect(poleX, 2 * density, poleX + 3 * density, h.toFloat(), p)
        // 4x3 checkered flag
        val cell = 8 * density
        val left = poleX + 3 * density
        val top = 2 * density
        for (r in 0 until 3) for (col in 0 until 4) {
            p.color = if ((r + col) % 2 == 0) Color.WHITE else 0xFF101418.toInt()
            c.drawRect(left + col * cell, top + r * cell, left + (col + 1) * cell, top + (r + 1) * cell, p)
        }
        return BitmapDrawable(ctx.resources, bmp)
    }
}
