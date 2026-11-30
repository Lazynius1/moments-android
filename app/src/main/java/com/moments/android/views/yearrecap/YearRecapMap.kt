package com.moments.android.views.yearrecap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.mapbox.geojson.Point
import com.mapbox.maps.ViewAnnotationAnchor
import com.mapbox.maps.extension.compose.MapboxMap
import com.mapbox.maps.extension.compose.animation.viewport.rememberMapViewportState
import com.mapbox.maps.extension.compose.annotation.ViewAnnotation
import com.mapbox.maps.extension.compose.rememberMapState
import com.mapbox.maps.extension.compose.style.BooleanValue
import com.mapbox.maps.extension.compose.style.standard.LightPresetValue
import com.mapbox.maps.extension.compose.style.standard.MapboxStandardStyle
import com.mapbox.maps.extension.compose.style.standard.ThemeValue
import com.mapbox.maps.extension.compose.style.standard.rememberStandardStyleState
import com.mapbox.maps.plugin.gestures.generated.GesturesSettings
import com.mapbox.maps.viewannotation.annotationAnchor
import com.mapbox.maps.viewannotation.geometry
import com.mapbox.maps.viewannotation.viewAnnotationOptions
import com.moments.android.views.feed.maps.FeedMaps
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Mapa oscuro de «Tus lugares»: Mapbox Standard (monocromo, noche), sin gestos y con pines
 * rosas que laten encuadrados como el `fitBounds` del prototipo (40/250 arriba, 40/300 abajo).
 * Sin token de Mapbox se dibujan solo los pines sobre fondo oscuro.
 */
@Composable
internal fun RecapPlacesMap(pins: List<YearRecap.Pin>, clock: RecapClock, modifier: Modifier = Modifier) {
    val distinct = remember(pins) {
        pins.distinctBy { (it.lat * 10_000).roundToInt() to (it.lng * 10_000).roundToInt() }.take(40)
    }
    val realDensity = LocalContext.current.resources.displayMetrics.density
    BoxWithConstraints(modifier.background(Color(0xFF0B0B0B))) {
        val density = LocalDensity.current
        val widthPx = constraints.maxWidth.toFloat()
        val heightPx = constraints.maxHeight.toFloat()
        val frame = with(density) {
            RecapMapFrame(
                widthPx = widthPx,
                heightPx = heightPx,
                sidePx = 40.dp.toPx(),
                topPx = 250.dp.toPx(),
                bottomPx = 300.dp.toPx(),
                worldTilePx = 512f * realDensity,
            )
        }
        val camera = remember(distinct, frame) { fitCamera(distinct, frame) }
        if (FeedMaps.hasMapboxToken()) {
            val viewport = rememberMapViewportState {
                setCameraOptions {
                    center(Point.fromLngLat(camera.lng, camera.lat))
                    zoom(camera.zoom)
                    pitch(0.0)
                    bearing(0.0)
                }
            }
            val mapState = rememberMapState {
                gesturesSettings = GesturesSettings {
                    scrollEnabled = false
                    pinchToZoomEnabled = false
                    rotateEnabled = false
                    pitchEnabled = false
                    doubleTapToZoomInEnabled = false
                    doubleTouchToZoomOutEnabled = false
                    quickZoomEnabled = false
                }
            }
            MapboxMap(
                modifier = Modifier.fillMaxSize(),
                mapViewportState = viewport,
                mapState = mapState,
                scaleBar = {},
                compass = {},
                style = {
                    MapboxStandardStyle(
                        standardStyleState = rememberStandardStyleState {
                            configurationsState.apply {
                                theme = ThemeValue.MONOCHROME
                                lightPreset = LightPresetValue.NIGHT
                                show3dObjects = BooleanValue(false)
                            }
                        },
                    )
                },
            ) {
                distinct.forEach { pin ->
                    ViewAnnotation(
                        options = viewAnnotationOptions {
                            geometry(Point.fromLngLat(pin.lng, pin.lat))
                            annotationAnchor { anchor(ViewAnnotationAnchor.CENTER) }
                            allowOverlap(true)
                        },
                    ) {
                        PulsingPin(clock)
                    }
                }
            }
        } else {
            // Respaldo estático: pines proyectados en Mercator con el mismo encuadre.
            Canvas(Modifier.fillMaxSize()) {
                val world = frame.worldTilePx * pow2(camera.zoom)
                val cx = lngToX(camera.lng)
                val cy = latToY(camera.lat)
                distinct.forEach { pin ->
                    val x = size.width / 2f + ((lngToX(pin.lng) - cx) * world).toFloat()
                    val y = size.height / 2f + ((latToY(pin.lat) - cy) * world).toFloat()
                    drawPulsingPin(Offset(x, y), clock.ms)
                }
            }
        }
    }
}

/** `.pin` + `@keyframes pulse` (1,8 s). */
@Composable
private fun PulsingPin(clock: RecapClock) {
    Box(Modifier.size(62.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            drawPulsingPin(center, clock.ms)
        }
    }
}

private fun DrawScope.drawPulsingPin(center: Offset, ms: Long) {
    val t = (ms % 1800L) / 1800f
    val dot = 9.dp.toPx()
    val spread = 22.dp.toPx() * t
    drawCircle(RecapColors.Pink.copy(alpha = 0.7f * (1f - t)), radius = dot + spread, center = center)
    drawCircle(Color.White, radius = dot, center = center)
    drawCircle(RecapColors.Pink, radius = dot - 3.dp.toPx(), center = center)
    drawCircle(Color.White, radius = dot, center = center, style = Stroke(width = 3.dp.toPx()))
}

private data class RecapMapFrame(
    val widthPx: Float,
    val heightPx: Float,
    val sidePx: Float,
    val topPx: Float,
    val bottomPx: Float,
    val worldTilePx: Float,
)

private data class RecapCamera(val lat: Double, val lng: Double, val zoom: Double)

private fun lngToX(lng: Double): Double = (lng + 180.0) / 360.0

private fun latToY(lat: Double): Double {
    val rad = Math.toRadians(lat.coerceIn(-85.0, 85.0))
    return (1.0 - ln(tan(rad) + 1.0 / kotlin.math.cos(rad)) / PI) / 2.0
}

private fun yToLat(y: Double): Double = Math.toDegrees(atan(sinh(PI * (1.0 - 2.0 * y))))

private fun pow2(zoom: Double): Double = Math.pow(2.0, zoom)

/** Equivalente a `fitBounds(pts, {paddingTopLeft:[40,250], paddingBottomRight:[40,300], maxZoom:14})`. */
private fun fitCamera(pins: List<YearRecap.Pin>, frame: RecapMapFrame): RecapCamera {
    if (pins.isEmpty()) return RecapCamera(40.4, -3.7, 5.0)
    val xs = pins.map { lngToX(it.lng) }
    val ys = pins.map { latToY(it.lat) }
    val minX = xs.min()
    val maxX = xs.max()
    val minY = ys.min()
    val maxY = ys.max()
    val availW = (frame.widthPx - frame.sidePx * 2).coerceAtLeast(frame.widthPx * 0.5f)
    val availH = (frame.heightPx - frame.topPx - frame.bottomPx).coerceAtLeast(frame.heightPx * 0.25f)
    val dx = (maxX - minX).coerceAtLeast(1e-9)
    val dy = (maxY - minY).coerceAtLeast(1e-9)
    val zoomX = log2(availW / (dx * frame.worldTilePx))
    val zoomY = log2(availH / (dy * frame.worldTilePx))
    val zoom = min(min(zoomX, zoomY), 14.0).coerceAtLeast(2.0)
    val world = frame.worldTilePx * pow2(zoom)
    val centerX = (minX + maxX) / 2.0
    // El hueco libre está más arriba que el centro de la pantalla: se baja la cámara.
    val shiftPx = (frame.bottomPx - frame.topPx) / 2.0
    val centerY = (minY + maxY) / 2.0 + shiftPx / world
    return RecapCamera(lat = yToLat(centerY), lng = centerX * 360.0 - 180.0, zoom = zoom)
}
