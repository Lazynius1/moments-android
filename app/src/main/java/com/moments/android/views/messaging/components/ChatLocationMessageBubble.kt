package com.moments.android.views.messaging.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.TurnRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mapbox.geojson.Point
import com.mapbox.maps.CameraOptions
import com.mapbox.maps.MapSnapshotOptions
import com.mapbox.maps.Size
import com.mapbox.maps.Snapshotter
import com.mapbox.maps.Style
import com.mapbox.maps.ViewAnnotationAnchor
import com.mapbox.maps.extension.compose.MapboxMap
import com.mapbox.maps.extension.compose.animation.viewport.rememberMapViewportState
import com.mapbox.maps.extension.compose.annotation.ViewAnnotation
import com.mapbox.maps.extension.compose.rememberMapState
import com.mapbox.maps.extension.compose.style.MapStyle
import com.mapbox.maps.plugin.gestures.generated.GesturesSettings
import com.mapbox.maps.viewannotation.annotationAnchor
import com.mapbox.maps.viewannotation.geometry
import com.mapbox.maps.viewannotation.viewAnnotationOptions
import com.moments.android.R
import com.moments.android.extensions.ProfileChromeIconButton
import com.moments.android.extensions.momentsChromeGlass
import com.moments.android.views.feed.maps.FeedMaps
import com.moments.android.views.feed.maps.MapRegionStore
import com.moments.android.views.feed.maps.MomentsMapStyle
import com.moments.android.views.feed.maps.MomentsMapboxStandardStyle
import com.moments.android.views.messaging.models.ChatLocationPayload
import com.moments.android.views.story.StoryRingAvatarView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.Date
import kotlin.coroutines.resume
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt

/** Port de `Views/Messaging/Components/ChatLocationMessageBubble.swift`. */

/** ≡ iOS `ChatMapSnapshotCache` (NSCache countLimit 80). */
object ChatMapSnapshotCache {
    private val cache = LruCache<String, Bitmap>(80)

    private fun key(lat: Double, lng: Double, widthPx: Int, heightPx: Int, dark: Boolean): String {
        val rLat = (lat * 1000).roundToInt() / 1000.0
        val rLng = (lng * 1000).roundToInt() / 1000.0
        return "$rLat,$rLng,${widthPx}x${heightPx},${if (dark) "d" else "l"}"
    }

    fun get(lat: Double, lng: Double, widthPx: Int, heightPx: Int, dark: Boolean): Bitmap? =
        cache.get(key(lat, lng, widthPx, heightPx, dark))

    fun put(bitmap: Bitmap, lat: Double, lng: Double, widthPx: Int, heightPx: Int, dark: Boolean) {
        cache.put(key(lat, lng, widthPx, heightPx, dark), bitmap)
    }
}

object ChatLocationLiveCountdownFormatter {
    /** Devuelve solo el valor `H:MM:SS` / `M:SS` — el wrapper localizado va en el call site Compose. */
    fun value(expiresAt: Date, now: Date = Date()): String {
        val seconds = max(0L, (expiresAt.time - now.time) / 1_000L)
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) {
            "%d:%02d:%02d".format(hours, minutes, secs)
        } else {
            "%d:%02d".format(minutes, secs)
        }
    }
}

private val designBubbleWidth = 276.dp
private val mapHeight = 150.dp
private val cardInset = 6.dp
private val bubbleShape = RoundedCornerShape(18.dp)
/** ≡ iOS MKMapSnapshotter span 0.01. */
private const val BUBBLE_SNAPSHOT_LON_DELTA = 0.01
/** ≡ iOS detail span 0.008. */
private const val DETAIL_MAP_LON_DELTA = 0.008

@Composable
fun ChatLocationMessageBubble(
    payload: ChatLocationPayload,
    isCurrentUser: Boolean,
    isLive: Boolean = false,
    isLiveActive: Boolean = false,
    expiresAt: Date? = null,
    senderId: String? = null,
    onStopLive: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val isDark = isSystemInDarkTheme()
    val canStopLive = isCurrentUser && isLive && isLiveActive && onStopLive != null
    val neutralBackground = if (isDark) Color(0xFF151C1D) else Color(0xFFE8EEF0)
    // Saliente: panel con el color de burbuja del chat (mapa intacto); recibida neutra.
    val outgoingPalette = chatOutgoingCardPalette()
    val cardBackground = outgoingPalette?.background ?: neutralBackground
    val bubbleWidth = ChatBubbleLayoutWidth.capped(designBubbleWidth)
    val reservedMinHeight = mapHeight + cardInset + 56.dp + if (canStopLive) 40.dp else 0.dp

    LaunchedEffect(isLiveActive) {
        if (!isLiveActive) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(1_000)
        }
    }

    val title = when {
        isLive && isLiveActive -> stringResource(R.string.chat_location_live_sharing)
        isLive -> stringResource(R.string.chat_location_live_ended)
        !payload.name.isNullOrBlank() -> payload.name
        else -> stringResource(R.string.chat_attachment_location)
    }
    val subtitle = when {
        isLive && isLiveActive && expiresAt != null -> stringResource(
            R.string.chat_location_live_remaining,
            ChatLocationLiveCountdownFormatter.value(expiresAt, Date(nowMillis)),
        )
        !payload.address.isNullOrBlank() -> payload.address
        else -> null
    }
    val iconTint = when {
        outgoingPalette != null -> outgoingPalette.primary
        isLive && isLiveActive -> Color(0xFF34C759)
        !isLive -> Color(0xFFFF3B30)
        isDark -> Color.White.copy(alpha = 0.7f)
        else -> Color.Black.copy(alpha = 0.6f)
    }

    Column(
        modifier
            .width(bubbleWidth)
            .heightIn(min = reservedMinHeight)
            .clip(bubbleShape)
            .background(cardBackground)
            .border(
                0.5.dp,
                outgoingPalette?.stroke ?: if (isDark) Color.White.copy(alpha = 0.1f) else Color.Black.copy(alpha = 0.08f),
                bubbleShape,
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .padding(horizontal = cardInset)
                    .padding(top = cardInset)
                    .fillMaxWidth()
                    .height(mapHeight)
                    .clip(RoundedCornerShape(14.dp)),
            ) {
                ChatLocationBubbleMapThumbnail(
                    latitude = payload.lat,
                    longitude = payload.lng,
                    isDark = isDark,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (!senderId.isNullOrBlank()) {
                        LiveLocationAvatarPin(
                            senderId = senderId,
                            avatarSize = 40.dp,
                            isActive = !isLive || isLiveActive,
                            isLive = isLive,
                        )
                    } else {
                        // Fallback para mensajes antiguos sin emisor.
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = Color.Red,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(cardBackground)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AttachmentIconView(
                    icon = if (isLive) AttachmentIcon.LIVE_LOCATION else AttachmentIcon.LOCATION,
                    preset = AttachmentIconPreset.LOCATION_BUBBLE_INFO,
                    tintColor = iconTint,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        color = outgoingPalette?.primary ?: if (isDark) Color.White else Color.Black,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = if (isLive) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    subtitle?.let {
                        Text(
                            it,
                            color = outgoingPalette?.secondary ?: if (isDark) Color.White.copy(alpha = 0.6f) else Color.Black.copy(alpha = 0.5f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (canStopLive) {
            HorizontalDivider(color = if (isDark) Color.White.copy(0.08f) else Color.Black.copy(0.08f))
            Row(
                Modifier
                    .fillMaxWidth()
                    // Base neutra: el rojo destructivo no pierde contraste sobre el color del chat.
                    .background(neutralBackground)
                    .background(Color.Red.copy(alpha = if (isDark) 0.12f else 0.08f))
                    .clickable { onStopLive?.invoke() }
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.StopCircle, null, tint = Color.Red, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.chat_location_stop_sharing),
                    color = Color.Red,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

/** Thumbnail estático ≡ iOS `MKMapSnapshotter` + cache. */
@Composable
private fun ChatLocationBubbleMapThumbnail(
    latitude: Double,
    longitude: Double,
    isDark: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val mapContentWidth = ChatBubbleLayoutWidth.capped(designBubbleWidth) - cardInset * 2
    val widthPx = with(density) { mapContentWidth.roundToPx() }
    val heightPx = with(density) { mapHeight.roundToPx() }
    var snapshot by remember(latitude, longitude, isDark, widthPx, heightPx) {
        mutableStateOf(
            ChatMapSnapshotCache.get(latitude, longitude, widthPx, heightPx, isDark),
        )
    }

    LaunchedEffect(latitude, longitude, isDark, widthPx, heightPx) {
        ChatMapSnapshotCache.get(latitude, longitude, widthPx, heightPx, isDark)?.let {
            snapshot = it
            return@LaunchedEffect
        }
        snapshot = null
        if (!FeedMaps.hasMapboxToken()) return@LaunchedEffect
        val bitmap = runCatching {
            captureMapboxSnapshot(
                context = context.applicationContext,
                latitude = latitude,
                longitude = longitude,
                widthPx = widthPx,
                heightPx = heightPx,
                dark = isDark,
            )
        }.getOrNull()
        if (bitmap != null) {
            ChatMapSnapshotCache.put(bitmap, latitude, longitude, widthPx, heightPx, isDark)
            snapshot = bitmap
        }
    }

    Box(
        modifier.background(
            if (isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.05f),
        ),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = snapshot
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                strokeWidth = 2.dp,
                color = if (isDark) Color.White.copy(0.5f) else Color.Black.copy(0.35f),
            )
        }
    }
}

/** ≡ MKMapSnapshotter via Mapbox `Snapshotter`. */
private suspend fun captureMapboxSnapshot(
    context: Context,
    latitude: Double,
    longitude: Double,
    widthPx: Int,
    heightPx: Int,
    dark: Boolean,
): Bitmap? = withContext(Dispatchers.Main) {
    val zoom = MapRegionStore.zoomFromLongitudeDelta(BUBBLE_SNAPSHOT_LON_DELTA)
    val options = MapSnapshotOptions.Builder()
        .size(Size(widthPx.toFloat(), heightPx.toFloat()))
        .build()
    val snapshotter = Snapshotter(context, options)
    // `destroy()` cancela por dentro y la cancelación vuelve a invocar el callback de `start`:
    // sin esta guarda, callback → destroy → callback… desborda la pila (scroll rápido).
    val released = java.util.concurrent.atomic.AtomicBoolean(false)
    fun release(cancelFirst: Boolean) {
        if (!released.compareAndSet(false, true)) return
        if (cancelFirst) runCatching { snapshotter.cancel() }
        runCatching { snapshotter.destroy() }
    }
    try {
        snapshotter.setStyleUri(if (dark) Style.DARK else Style.MAPBOX_STREETS)
        snapshotter.setCamera(
            CameraOptions.Builder()
                .center(Point.fromLngLat(longitude, latitude))
                .zoom(zoom)
                .pitch(MomentsMapStyle.CAMERA_PITCH)
                .bearing(0.0)
                .build(),
        )
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { release(cancelFirst = true) }
            snapshotter.start { bitmap, _ ->
                if (released.get()) return@start
                if (cont.isActive) cont.resume(bitmap)
                release(cancelFirst = false)
            }
        }
    } catch (_: Exception) {
        release(cancelFirst = false)
        null
    }
}

@Composable
fun ChatLocationDetailView(
    payload: ChatLocationPayload,
    isLive: Boolean = false,
    isLiveActive: Boolean = false,
    expiresAt: Date? = null,
    canStopLive: Boolean = false,
    senderId: String? = null,
    accentColor: Color = Color(0xFF007AFF),
    accentColorRed: Color = Color.Red,
    onClose: () -> Unit,
    onStopLive: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isDark = isSystemInDarkTheme()
    val scope = rememberCoroutineScope()
    var mapTypeHybrid by remember { mutableStateOf(false) }
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val detailZoom = remember { MapRegionStore.zoomFromLongitudeDelta(DETAIL_MAP_LON_DELTA) }
    val point = remember(payload.lat, payload.lng) { Point.fromLngLat(payload.lng, payload.lat) }
    val mapViewportState = rememberMapViewportState {
        setCameraOptions {
            center(point)
            zoom(detailZoom)
            pitch(MomentsMapStyle.CAMERA_PITCH)
            bearing(0.0)
        }
    }
    val mapState = rememberMapState {
        gesturesSettings = GesturesSettings {
            pitchEnabled = false
        }
    }
    val markerTint = if (isLive && isLiveActive) Color(0xFF34C759) else Color.Red
    val cardBg = if (isDark) Color(0xFF0B1215) else Color(0xFFFAF9F6)
    val bottomShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

    LaunchedEffect(isLive, isLiveActive) {
        if (!isLive || !isLiveActive) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(1_000)
        }
    }

    LaunchedEffect(payload.lat, payload.lng) {
        mapViewportState.setCameraOptions {
            center(Point.fromLngLat(payload.lng, payload.lat))
            zoom(detailZoom)
            pitch(MomentsMapStyle.CAMERA_PITCH)
            bearing(0.0)
        }
    }

    val title = when {
        isLive && isLiveActive -> stringResource(R.string.chat_location_live_sharing)
        isLive -> stringResource(R.string.chat_location_live_ended)
        !payload.name.isNullOrBlank() -> payload.name
        else -> stringResource(R.string.chat_attachment_location)
    }
    val subtitle = when {
        isLive && isLiveActive && expiresAt != null -> stringResource(
            R.string.chat_location_live_remaining,
            ChatLocationLiveCountdownFormatter.value(expiresAt, Date(nowMillis)),
        )
        !payload.address.isNullOrBlank() -> payload.address
        else -> null
    }

    fun openMaps(directions: Boolean) {
        val point = "${payload.lat},${payload.lng}"
        val name = Uri.encode(payload.name ?: context.getString(R.string.chat_attachment_location))
        // De la app de navegación a cualquier app de mapas y, si no hay ninguna, al navegador.
        val candidates = buildList {
            if (directions) add("google.navigation:q=$point")
            add("geo:$point?q=$point($name)")
            add(
                if (directions) "https://www.google.com/maps/dir/?api=1&destination=$point"
                else "https://www.google.com/maps/search/?api=1&query=$point",
            )
        }
        candidates.any { uri ->
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri))) }.isSuccess
        }
    }

    fun stopLiveSharing() {
        onClose()
        scope.launch {
            delay(350)
            onStopLive?.invoke()
        }
    }

    fun recenter() {
        mapViewportState.setCameraOptions {
            center(Point.fromLngLat(payload.lng, payload.lat))
            zoom(detailZoom)
            pitch(MomentsMapStyle.CAMERA_PITCH)
            bearing(0.0)
        }
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (FeedMaps.hasMapboxToken()) {
            MapboxMap(
                modifier = Modifier.fillMaxSize(),
                mapViewportState = mapViewportState,
                mapState = mapState,
                // ≡ iOS `.mapStyle(hybrid ? .hybrid : .standard)`
                style = {
                    if (mapTypeHybrid) {
                        MapStyle(style = Style.SATELLITE_STREETS)
                    } else {
                        MomentsMapboxStandardStyle(realisticElevation = false)
                    }
                },
            ) {
                ViewAnnotation(
                    options = viewAnnotationOptions {
                        geometry(point)
                        annotationAnchor { anchor(ViewAnnotationAnchor.CENTER) }
                        allowOverlap(true)
                    },
                ) {
                    if (!senderId.isNullOrBlank()) {
                        LiveLocationAvatarPin(
                            senderId = senderId,
                            avatarSize = 48.dp,
                            isActive = !isLive || isLiveActive,
                            isLive = isLive,
                        )
                    } else {
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = markerTint,
                            modifier = Modifier
                                .size(34.dp)
                                .shadow(3.dp, CircleShape),
                        )
                    }
                }
            }
        } else {
            Box(Modifier.fillMaxSize().background(Color.Gray.copy(0.2f)), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.LocationOn, null, tint = markerTint, modifier = Modifier.size(48.dp))
            }
        }

        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            ProfileChromeIconButton(Icons.Default.Close, onClick = onClose, size = 42.dp, iconSize = 16.dp)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProfileChromeIconButton(
                    if (mapTypeHybrid) Icons.Default.Map else Icons.Default.Public,
                    onClick = { mapTypeHybrid = !mapTypeHybrid },
                    size = 42.dp,
                    iconSize = 16.dp,
                )
                ProfileChromeIconButton(
                    Icons.Default.MyLocation,
                    onClick = ::recenter,
                    size = 42.dp,
                    iconSize = 16.dp,
                )
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(bottomShape)
                .momentsChromeGlass(bottomShape, interactive = false)
                .background(cardBg.copy(alpha = 0.92f))
                // Dialog edge-to-edge (`decorFitsSystemWindows = false`): sin esto la
                // tarjeta queda bajo la barra de navegación / botones del sistema.
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(top = 18.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                AttachmentIconView(
                    icon = if (isLive) AttachmentIcon.LIVE_LOCATION else AttachmentIcon.LOCATION,
                    preset = AttachmentIconPreset.LOCATION_DETAIL_CARD,
                    tintColor = markerTint,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        color = if (isDark) Color.White else Color.Black,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (isLive) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    subtitle?.let {
                        Text(
                            it,
                            color = if (isDark) Color.White.copy(0.65f) else Color.Black.copy(0.55f),
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                LocationActionButton(
                    label = stringResource(R.string.chat_location_directions),
                    icon = Icons.Default.TurnRight,
                    tint = accentColor,
                    isDark = isDark,
                    onClick = { openMaps(directions = true) },
                    modifier = Modifier.weight(1f),
                )
                LocationActionButton(
                    label = stringResource(R.string.chat_location_open_maps),
                    icon = Icons.Default.Map,
                    tint = null,
                    isDark = isDark,
                    onClick = { openMaps(directions = false) },
                    modifier = Modifier.weight(1f),
                )
            }
            if (canStopLive) {
                LocationActionButton(
                    label = stringResource(R.string.chat_location_stop_sharing),
                    icon = Icons.Default.StopCircle,
                    tint = accentColorRed,
                    isDark = isDark,
                    onClick = ::stopLiveSharing,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun LocationActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color?,
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val stroke = if (isDark) Color.White.copy(0.12f) else Color.Black.copy(0.08f)
    val content = if (tint == null) {
        if (isDark) Color.White else Color.Black
    } else {
        Color.White
    }
    Row(
        modifier
            .clip(shape)
            .momentsChromeGlass(shape, interactive = true, tint = tint?.copy(alpha = 0.92f))
            .border(1.dp, stroke, shape)
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = content, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, color = content, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Port de `LiveLocationAvatarPin` — gota B + `reversedMask` + icono live/fija. */
@Composable
fun LiveLocationAvatarPin(
    senderId: String,
    avatarSize: Dp = 44.dp,
    isActive: Boolean = true,
    isLive: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val headDiameter = avatarSize + 8.dp
    val tipHeight = headDiameter * 0.38f
    val totalHeight = headDiameter + tipHeight
    val cutoutSize = maxOf(18.dp, avatarSize * 0.48f)
    val badgeShift = 2.dp
    val pinShape = LocationAvatarPinSilhouette(cutoutSize, badgeShift)
    val badgeIconSize = cutoutSize * 0.92f
    val badgeIcon = if (isLive) AttachmentIcon.LIVE_LOCATION else AttachmentIcon.LOCATION
    val badgeTint = when {
        isLive && isActive -> Color(0xFF34C759) // ≡ SwiftUI .green
        isLive -> Color.Black.copy(alpha = 0.55f)
        else -> Color.Red
    }

    Box(
        modifier = modifier.size(width = headDiameter, height = totalHeight),
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            Modifier
                .matchParentSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithContent {
                    drawContent()
                    val cut = with(density) { cutoutSize.toPx() }
                    val shift = with(density) { badgeShift.toPx() }
                    val head = with(density) { headDiameter.toPx() }
                    drawCircle(
                        color = Color.White,
                        radius = cut / 2f,
                        center = Offset(
                            x = head - cut / 2f + shift,
                            y = head - cut / 2f + shift,
                        ),
                        blendMode = BlendMode.SrcOver,
                    )
                },
        ) {
            Box(
                Modifier
                    .matchParentSize()
                    .shadow(
                        3.dp,
                        pinShape,
                        ambientColor = Color.Black.copy(0.25f),
                        spotColor = Color.Black.copy(0.25f),
                    )
                    .background(Color.White, pinShape),
            )
            Box(
                Modifier.size(headDiameter),
                contentAlignment = Alignment.Center,
            ) {
                StoryRingAvatarView(userId = senderId, size = avatarSize)
                if (!isActive) {
                    Box(
                        Modifier
                            .size(avatarSize)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.35f)),
                    )
                }
            }
        }

        Box(
            Modifier
                .size(headDiameter)
                .align(Alignment.TopCenter),
        ) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = badgeShift, y = badgeShift)
                    .size(badgeIconSize),
                contentAlignment = Alignment.Center,
            ) {
                // Halo mínimo del mismo tint (≡ iOS blur 0.35 + opacity 0.55) + glifo.
                AttachmentIconView(
                    icon = badgeIcon,
                    size = badgeIconSize,
                    tintColor = badgeTint,
                    modifier = Modifier
                        .blur(0.35.dp)
                        .graphicsLayer { alpha = 0.55f },
                )
                AttachmentIconView(
                    icon = badgeIcon,
                    size = badgeIconSize,
                    tintColor = badgeTint,
                )
            }
        }
    }
}

/** ≡ iOS `LocationAvatarPinSilhouette` — path único cabeza + punta. */
internal class LocationAvatarPinSilhouette(
    private val badgeDiameter: Dp = 0.dp,
    private val badgeShift: Dp = 2.dp,
    private val shortTip: Boolean = false,
) : Shape {
    override fun createOutline(
        size: androidx.compose.ui.geometry.Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val headR = size.width / 2f
        val cx = size.width / 2f
        val cy = headR
        val tipX = cx
        val tipY = size.height
        val leftJoinX = cx - headR * (if (shortTip) 0.38f else 0.72f)
        val leftJoinY = cy + headR * (if (shortTip) 0.925f else 0.70f)
        val rightJoinX = cx + headR * (if (shortTip) 0.38f else 0.72f)
        val rightJoinY = cy + headR * (if (shortTip) 0.925f else 0.70f)
        val leftCtrlX = cx - headR * 0.35f
        val leftCtrlY = cy + headR * 1.05f
        val rightCtrlX = cx + headR * 0.35f
        val rightCtrlY = cy + headR * 1.05f

        // atan2 = matemático (CCW+); Android arcTo = 0° a las 3h, sweep+ = horario.
        val leftDeg = Math.toDegrees(atan2(leftJoinY - cy, leftJoinX - cx).toDouble()).toFloat()
        val rightDeg = Math.toDegrees(atan2(rightJoinY - cy, rightJoinX - cx).toDouble()).toFloat()
        val topDeg = -90f

        fun sweepClockwise(from: Float, to: Float): Float {
            var sweep = to - from
            if (sweep < 0f) sweep += 360f
            return sweep
        }

        val path = Path().apply {
            // Cima → lado derecho → punta → lado izquierdo → cima.
            moveTo(cx, cy - headR)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(
                    left = cx - headR,
                    top = cy - headR,
                    right = cx + headR,
                    bottom = cy + headR,
                ),
                startAngleDegrees = topDeg,
                // De cima (−90) a rightJoin (~40) en sentido horario Android = por la derecha.
                sweepAngleDegrees = sweepClockwise(topDeg, rightDeg),
                forceMoveTo = false,
            )
            quadraticTo(rightCtrlX, rightCtrlY, tipX, tipY)
            quadraticTo(leftCtrlX, leftCtrlY, leftJoinX, leftJoinY)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(
                    left = cx - headR,
                    top = cy - headR,
                    right = cx + headR,
                    bottom = cy + headR,
                ),
                startAngleDegrees = leftDeg,
                // De leftJoin (~140) a cima (−90/+270) horario: por la izquierda hacia arriba.
                sweepAngleDegrees = sweepClockwise(leftDeg, topDeg),
                forceMoveTo = false,
            )
            close()
            if (badgeDiameter > 0.dp) {
                val badge = with(density) { badgeDiameter.toPx() }
                val shift = with(density) { badgeShift.toPx() }
                addOval(androidx.compose.ui.geometry.Rect(size.width - badge + shift, size.width - badge + shift, size.width + shift, size.width + shift))
            }
        }
        return Outline.Generic(path)
    }
}
