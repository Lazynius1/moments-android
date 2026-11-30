package com.moments.android.views.yearrecap

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.moments.android.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Pantallas del reproductor, en orden. Duraciones del README (ms). */
internal enum class RecapSlide(val durationMs: Long, val lightChrome: Boolean = false) {
    Intro(5200),
    Numbers(5800, lightChrome = true),
    Month(6500),
    Places(6200),
    People(6000),
    Star(6200, lightChrome = true),
    Echoes(5200),
    Soundtrack(6000),
    Personality(7000),
    Final(9000),
    JustStarted(6000),
    ;

    companion object {
        /** Se saltan las pantallas sin datos; `isLight` → versión corta. */
        fun build(recap: YearRecap): List<RecapSlide> {
            if (recap.isLight) return listOf(Intro, JustStarted, Final)
            return buildList {
                add(Intro)
                add(Numbers)
                if (recap.topMonth != null) add(Month)
                if (recap.places.distinct > 0) add(Places)
                if (recap.topPeople.isNotEmpty()) add(People)
                if (recap.moments.top != null) add(Star)
                if (recap.echoes.count > 0) add(Echoes)
                if (recap.stories.topSong != null) add(Soundtrack)
                add(Personality)
                add(Final)
            }
        }
    }
}

@Composable
internal fun RecapSlideContent(
    slide: RecapSlide,
    recap: YearRecap,
    onSharePersonality: () -> Unit,
    onShareFinal: () -> Unit,
    onShareMore: () -> Unit,
) {
    val clock = rememberRecapClock()
    val locale = recapLocale()
    Box(Modifier.fillMaxSize().clipToBounds()) {
        when (slide) {
            RecapSlide.Intro -> IntroSlide(recap, clock)
            RecapSlide.Numbers -> NumbersSlide(recap, clock, locale)
            RecapSlide.Month -> MonthSlide(recap, clock, locale)
            RecapSlide.Places -> PlacesSlide(recap, clock, locale)
            RecapSlide.People -> PeopleSlide(recap, clock)
            RecapSlide.Star -> StarSlide(recap, clock, locale)
            RecapSlide.Echoes -> EchoesSlide(recap, clock, locale)
            RecapSlide.Soundtrack -> SoundtrackSlide(recap, clock)
            RecapSlide.Personality -> PersonalitySlide(recap, clock, locale, onSharePersonality)
            RecapSlide.Final -> FinalSlide(recap, clock, locale, onShareFinal, onShareMore)
            RecapSlide.JustStarted -> JustStartedSlide(recap, clock)
        }
    }
}

// MARK: - 0 · Intro

@Composable
private fun IntroSlide(recap: YearRecap, clock: RecapClock) {
    val locale = recapLocale()
    val year = recap.year.toString()
    val yourYear = stringResource(R.string.year_recap_intro_marquee).uppercase(locale)
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink)
            .recapGrain(clock),
    ) {
        MarqueeRow(List(4) { year }.joinToString(" "), clock, Modifier.padding(top = 60.dp))
        MarqueeRow("MOMENTS MOMENTS", clock, Modifier.padding(top = 205.dp), reverse = true)
        MarqueeRow(List(4) { year }.joinToString(" "), clock, Modifier.align(Alignment.BottomStart).padding(bottom = 200.dp))
        MarqueeRow(
            List(3) { yourYear }.joinToString(" "),
            clock,
            Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 40.dp)
                .graphicsLayer { alpha = 0.9f },
            reverse = true,
            filled = true,
            color = RecapColors.Pink,
        )
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        ) {
            MorphingBlob(clock, Modifier.pop(clock, 200)) { avatarModifier ->
                RecapOwnAvatar(recap.profileImageURL, avatarModifier)
            }
            RText(
                accentText(stringResource(R.string.year_recap_intro_title), 54f, 60f, RecapColors.Lime),
                recapStyle(54f, letterSpacingEm = -0.04f, lineHeight = 0.9f, align = TextAlign.Center),
                Modifier.rise(clock, 600),
            )
            RText(
                handle(recap.username),
                recapStyle(15f, FontWeight.Bold, Color.White.copy(alpha = 0.8f)),
                Modifier.rise(clock, 900),
            )
        }
    }
}

// MARK: - 1 · Números

@Composable
private fun NumbersSlide(recap: YearRecap, clock: RecapClock, locale: Locale) {
    val insets = LocalRecapInsets.current
    val stories = rememberCountUp(clock, recap.stories.count)
    val moments = rememberCountUp(clock, recap.moments.count)
    val days = rememberCountUp(clock, recap.activeDays)
    val digits = RecapFormat.number(recap.stories.count, locale).length
    val hugeSize = when {
        digits <= 2 -> 230f
        digits == 3 -> 170f
        digits == 4 -> 128f
        else -> 104f
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Lime)
            .recapGrain(clock),
    ) {
        RecapPad {
            RecapKicker(stringResource(R.string.year_recap_numbers_kicker), RecapColors.Ink, Modifier.rise(clock))
            RText(
                RecapFormat.number(stories, locale),
                recapStyle(hugeSize, color = RecapColors.Pink, letterSpacingEm = -0.08f, lineHeight = 0.78f),
                Modifier
                    .padding(top = 30.dp)
                    .rise(clock, 150),
                maxLines = 1,
                softWrap = false,
            )
            RText(
                pluralStringResource(R.plurals.year_recap_stories_word, recap.stories.count),
                recapStyle(64f, color = RecapColors.Ink, serif = true, lineHeight = 1f),
                Modifier
                    .offset(y = (-6).dp)
                    .rise(clock, 350),
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.height(IntrinsicSize.Min)) {
                NumberChip(
                    RecapFormat.number(moments, locale),
                    pluralStringResource(R.plurals.year_recap_moments_word, recap.moments.count),
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .rise(clock, 600),
                )
                NumberChip(
                    RecapFormat.number(days, locale),
                    pluralStringResource(R.plurals.year_recap_days_word, recap.activeDays),
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .rise(clock, 750),
                )
            }
        }
        val followers = recap.newFollowers ?: 0
        if (followers > 0) {
            RecapStickerCircle(
                color = RecapColors.Purple,
                size = 132.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = insets.top + 76.dp + 166.dp, end = 22.dp)
                    .graphicsLayer {
                        // popin (0,9 s) y luego `@keyframes wob` en bucle de 3 s.
                        val p = clock.progress(900, 700)
                        val e = PopEasing.transform(p)
                        alpha = e.coerceIn(0f, 1f)
                        val wobT = ((clock.ms - 1600L).coerceAtLeast(0L) % 3000L) / 3000f
                        val wob = if (wobT < 0.5f) InOutEasing.transform(wobT * 2f) else InOutEasing.transform((1f - wobT) * 2f)
                        val s = (0.2f + 0.8f * e) * (1f + 0.05f * wob)
                        scaleX = s
                        scaleY = s
                        rotationZ = 12f - 12f * (1f - e) - 20f * wob
                    },
            ) {
                RText(
                    "+${RecapFormat.number(followers, locale)}",
                    recapStyle(34f, letterSpacingEm = -0.02f, lineHeight = 1f, align = TextAlign.Center),
                )
                RText(
                    pluralStringResource(R.plurals.year_recap_new_followers, followers),
                    recapStyle(15f, letterSpacingEm = -0.02f, lineHeight = 1.05f, align = TextAlign.Center),
                )
            }
        }
    }
}

@Composable
private fun NumberChip(value: String, label: String, modifier: Modifier) {
    Column(
        modifier
            .background(RecapColors.Ink, RoundedCornerShape(26.dp))
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp),
    ) {
        RText(value, recapStyle(52f, letterSpacingEm = -0.05f, lineHeight = 0.9f), maxLines = 1, softWrap = false)
        RText(label, recapStyle(15f, FontWeight.SemiBold, Color.White.copy(alpha = 0.85f), lineHeight = 1.15f))
    }
}

// MARK: - 2 · Tu mes

@Composable
private fun MonthSlide(recap: YearRecap, clock: RecapClock, locale: Locale) {
    val insets = LocalRecapInsets.current
    val topMonth = recap.topMonth ?: 0
    val monthName = RecapFormat.monthName(topMonth, locale)
    val maxCount = max(recap.byMonth.maxOrNull() ?: 0, 1)
    val first = recap.moments.first
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Purple)
            .recapGrain(clock),
    ) {
        VerticalMonth(
            monthName.uppercase(locale),
            clock,
            Modifier
                .offset(x = (-6).dp)
                .padding(top = insets.top + 72.dp),
        )
        RecapPad(start = 140.dp) {
            RecapKicker(stringResource(R.string.year_recap_month_kicker), Color.White, Modifier.rise(clock))
            RText(
                accentText(stringResource(R.string.year_recap_month_title, monthName), 40f),
                recapStyle(40f, letterSpacingEm = -0.03f, lineHeight = 0.95f),
                Modifier
                    .padding(top = 8.dp)
                    .rise(clock, 200),
            )
            val times = recap.byMonth.getOrElse(topMonth) { 0 }
            val meta = buildString {
                append(pluralStringResource(R.plurals.year_recap_month_times, times, times))
                val weekday = recap.activeWeekday
                val hour = recap.activeHour
                if (weekday != null && hour != null) {
                    append(' ')
                    append(
                        stringResource(
                            R.string.year_recap_month_when,
                            RecapFormat.weekdayName(weekday, locale),
                            RecapFormat.hour(hour, locale),
                        ),
                    )
                }
            }
            RText(
                meta,
                recapStyle(16f, FontWeight.SemiBold, Color.White.copy(alpha = 0.9f), lineHeight = 1.3f),
                Modifier
                    .padding(top = 12.dp)
                    .rise(clock, 350),
            )
            MonthChart(recap.byMonth, topMonth, maxCount, clock, locale, Modifier.padding(top = 26.dp))
        }
        if (first != null) {
            RecapPolaroid(
                imageUrl = first.thumbnailURL,
                caption = stringResource(R.string.year_recap_first_moment),
                detail = listOfNotNull(
                    RecapFormat.dayMonth(first.date, recap.timeZone, locale).takeIf { it.isNotBlank() },
                    first.location?.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 22.dp, bottom = insets.bottom + 34.dp)
                    .graphicsLayer {
                        val p = clock.progress(1400, 900)
                        val e = DropEasing.transform(p)
                        alpha = e.coerceIn(0f, 1f)
                        translationY = -60.dp.toPx() * (1f - e)
                        rotationZ = -20f + 26f * e
                    },
            )
        }
    }
}

@Composable
private fun VerticalMonth(text: String, clock: RecapClock, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val available = constraints.maxHeight
        val fontSize = remember(text, available) {
            var size = 128f
            while (size > 60f) {
                val width = measurer.measure(text, recapStyle(size, letterSpacingEm = -0.06f, lineHeight = 0.8f)).size.width
                if (available == Constraints.Infinity || width <= available) break
                size -= 6f
            }
            size
        }
        Box(
            Modifier
                .graphicsLayer {
                    val e = SlideEasing.transform(clock.progress(50, 900))
                    alpha = e.coerceIn(0f, 1f)
                    translationX = size.width * 1.2f * (1f - e)
                }
                .layout { measurable, _ ->
                    val placeable = measurable.measure(Constraints())
                    layout(placeable.height, placeable.width) {
                        placeable.placeWithLayer(
                            x = (placeable.height - placeable.width) / 2,
                            y = (placeable.width - placeable.height) / 2,
                        ) { rotationZ = 90f }
                    }
                },
        ) {
            RText(
                text,
                recapStyle(fontSize, color = RecapColors.Lime, letterSpacingEm = -0.06f, lineHeight = 0.8f),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun MonthChart(values: List<Int>, hot: Int, maxCount: Int, clock: RecapClock, locale: Locale, modifier: Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .height(190.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        values.forEachIndexed { index, value ->
            val isHot = index == hot
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
            ) {
                val fraction = max(0.04f, value.toFloat() / maxCount)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(max(10f, 168f * fraction).dp)
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            scaleY = GrowEasing.transform(clock.progress(400 + index * 50, 900)).coerceAtLeast(0f)
                        }
                        .drawBehind {
                            val radius = CornerRadius(20.dp.toPx())
                            if (isHot) {
                                // `box-shadow: 0 0 30px rgba(200,255,61,.7)`
                                listOf(14f to 0.12f, 8f to 0.2f, 3f to 0.35f).forEach { (grow, a) ->
                                    val g = grow.dp.toPx()
                                    drawRoundRect(
                                        color = RecapColors.Lime.copy(alpha = a),
                                        topLeft = Offset(-g, -g),
                                        size = Size(size.width + g * 2, size.height + g * 2),
                                        cornerRadius = CornerRadius(radius.x + g),
                                    )
                                }
                            }
                            drawRoundRect(
                                color = if (isHot) RecapColors.Lime else Color.White.copy(alpha = 0.28f),
                                cornerRadius = radius,
                            )
                        },
                )
                RText(
                    RecapFormat.monthInitial(index, locale),
                    recapStyle(11f, color = Color.White.copy(alpha = 0.8f), align = TextAlign.Center),
                    maxLines = 1,
                )
            }
        }
    }
}

// MARK: - 3 · Tus lugares

@Composable
private fun PlacesSlide(recap: YearRecap, clock: RecapClock, locale: Locale) {
    val count = rememberCountUp(clock, recap.places.distinct)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        RecapPlacesMap(recap.places.pins, clock, Modifier.fillMaxSize())
        // `.shade` — además hace de escudo: el mapa no recibe toques (los gestiona el reproductor).
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black,
                        0.34f to Color.Black.copy(alpha = 0.2f),
                        0.55f to Color.Black.copy(alpha = 0.15f),
                        0.82f to Color.Black,
                    ),
                )
                .recapTouchShield(),
        )
        RecapPad {
            RText(
                RecapFormat.number(count, locale),
                recapStyle(150f, color = RecapColors.Lime, letterSpacingEm = -0.07f, lineHeight = 0.8f),
                Modifier.rise(clock),
                maxLines = 1,
                softWrap = false,
            )
            RText(
                accentText(pluralStringResource(R.plurals.year_recap_places_title, recap.places.distinct), 42f),
                recapStyle(42f, letterSpacingEm = -0.03f, lineHeight = 0.92f),
                Modifier.rise(clock, 200),
            )
            Spacer(Modifier.weight(1f))
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                recap.places.top.take(3).forEachIndexed { index, place ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .rise(clock, 500 + index * 150)
                            .background(Color.White.copy(alpha = 0.1f), RoundedCornerShape(22.dp))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        RText(
                            "${index + 1}",
                            recapStyle(30f, color = RecapColors.Lime, lineHeight = 1f),
                            Modifier.width(26.dp),
                        )
                        RText(place.name, recapStyle(19f, lineHeight = 1.05f), Modifier.weight(1f), maxLines = 2)
                        RText("${RecapFormat.number(place.count, locale)}×", recapStyle(14f, color = Color.White.copy(alpha = 0.6f)))
                    }
                }
            }
        }
    }
}

// MARK: - 4 · Tu gente

private val OrbitOffsets = listOf(0f to 0f, -118f to -118f, 118f to -118f, -118f to 118f, 118f to 118f)

@Composable
private fun PeopleSlide(recap: YearRecap, clock: RecapClock) {
    val people = recap.topPeople.take(5)
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Pink)
            .recapGrain(clock),
    ) {
        RecapPad {
            RText(
                accentText(stringResource(R.string.year_recap_people_title), 76f, 84f, RecapColors.Ink),
                recapStyle(76f, letterSpacingEm = -0.05f, lineHeight = 0.85f),
                Modifier.rise(clock),
            )
            Spacer(Modifier.weight(1f))
            RText(
                stringResource(R.string.year_recap_people_private),
                recapStyle(14f, FontWeight.Bold),
                Modifier
                    .align(Alignment.CenterHorizontally)
                    .rise(clock, 1400)
                    .background(Color.Black.copy(alpha = 0.22f), RoundedCornerShape(99.dp))
                    .padding(horizontal = 16.dp, vertical = 9.dp),
            )
        }
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                // `.ring` punteado girando (30 s).
                Canvas(
                    Modifier
                        .size(300.dp)
                        .graphicsLayer { rotationZ = (clock.ms % 30_000L) / 30_000f * 360f },
                ) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.45f),
                        style = Stroke(
                            width = 2.dp.toPx(),
                            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(
                                floatArrayOf(6.dp.toPx(), 6.dp.toPx()),
                            ),
                        ),
                        radius = size.minDimension / 2f - 1.dp.toPx(),
                    )
                }
                people.forEachIndexed { index, person ->
                    PersonBubble(person, isFirst = index == 0, modifier = Modifier.pop(clock, 300 + index * 180))
                }
            },
        ) { measurables, constraints ->
            val placeables = measurables.map { it.measure(Constraints()) }
            layout(constraints.maxWidth, constraints.maxHeight) {
                val cx = constraints.maxWidth / 2
                val cy = (constraints.maxHeight * 0.56f).toInt()
                placeables.forEachIndexed { index, placeable ->
                    val offset = if (index == 0) 0f to 0f else OrbitOffsets.getOrElse(index - 1) { 0f to 0f }
                    val dx = offset.first.dp.roundToPx()
                    val dy = offset.second.dp.roundToPx()
                    placeable.place(cx + dx - placeable.width / 2, cy + dy - placeable.height / 2)
                }
            }
        }
    }
}

@Composable
private fun PersonBubble(person: YearRecap.Person, isFirst: Boolean, modifier: Modifier) {
    val photoSize = if (isFirst) 136.dp else 84.dp
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box {
            Box(
                Modifier
                    .size(photoSize)
                    .clip(CircleShape)
                    .background(RecapColors.Purple)
                    .border(if (isFirst) 6.dp else 4.dp, if (isFirst) RecapColors.Lime else Color.White, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (!person.profileImageURL.isNullOrBlank()) {
                    AsyncImage(
                        model = person.profileImageURL,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(if (isFirst) 6.dp else 4.dp)
                            .clip(CircleShape),
                    )
                } else {
                    RText(person.username.take(1).uppercase().ifBlank { "?" }, recapStyle(30f))
                }
            }
            if (isFirst) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 14.dp, y = (-10).dp)
                        .size(46.dp)
                        .graphicsLayer { rotationZ = 12f }
                        .background(RecapColors.Lime, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    RText("#1", recapStyle(22f, color = RecapColors.Ink, lineHeight = 1f))
                }
            }
        }
        RText(
            handle(person.username),
            recapStyle(13f),
            Modifier
                .background(RecapColors.Ink, RoundedCornerShape(99.dp))
                .padding(horizontal = 9.dp, vertical = 3.dp),
            maxLines = 1,
        )
    }
}

// MARK: - 5 · Momento estrella

private data class HeartParticle(val emoji: String, val dx: Float, val dy: Float, val rotation: Float, val delay: Int)

@Composable
private fun StarSlide(recap: YearRecap, clock: RecapClock, locale: Locale) {
    val top = recap.moments.top ?: return
    val received = rememberCountUp(clock, recap.moments.reactionsReceived)
    val given = rememberCountUp(clock, recap.reactionsGiven)
    val favorite = signatureEmoji(recap.signatureReaction)
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Cream)
            .recapGrain(clock),
    ) {
        val imageHeight = (maxHeight - 520.dp).coerceIn(170.dp, 300.dp)
        RecapPad {
            RText(
                accentText(stringResource(R.string.year_recap_star_title), 56f, 62f, RecapColors.Orange),
                recapStyle(56f, color = RecapColors.Ink, letterSpacingEm = -0.045f, lineHeight = 0.88f),
                Modifier.rise(clock),
            )
            RecapPolaroid(
                imageUrl = top.thumbnailURL,
                caption = listOfNotNull(
                    top.location?.takeIf { it.isNotBlank() },
                    RecapFormat.dayMonth(top.date, recap.timeZone, locale).takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                detail = null,
                width = 270.dp,
                imageHeight = imageHeight,
                padding = 12.dp,
                captionSize = 22f,
                radius = 8.dp,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .padding(top = 22.dp)
                    .graphicsLayer {
                        val e = DropEasing.transform(clock.progress(300, 1000))
                        alpha = e.coerceIn(0f, 1f)
                        val s = 0.6f + 0.4f * e
                        scaleX = s
                        scaleY = s
                        rotationZ = -14f + 11f * e
                    },
                overlay = {
                    RecapStickerCircle(
                        color = RecapColors.Pink,
                        size = 104.dp,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .offset(x = 22.dp, y = (-22).dp)
                            .pop(clock, 1000, baseRotation = 14f),
                    ) {
                        RText(RecapFormat.number(top.reactions, locale), recapStyle(40f, lineHeight = 1f, align = TextAlign.Center))
                        RText(
                            pluralStringResource(R.plurals.year_recap_reactions_word, top.reactions),
                            recapStyle(13f, lineHeight = 1f, align = TextAlign.Center),
                        )
                    }
                },
            )
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.height(IntrinsicSize.Min)) {
                StatCell(RecapFormat.number(received, locale), stringResource(R.string.year_recap_star_received), Modifier.weight(1f).fillMaxHeight().rise(clock, 1100))
                StatCell(RecapFormat.number(given, locale), stringResource(R.string.year_recap_star_given), Modifier.weight(1f).fillMaxHeight().rise(clock, 1250))
                if (favorite != null) {
                    StatCell(favorite, stringResource(R.string.year_recap_star_favorite), Modifier.weight(1f).fillMaxHeight().rise(clock, 1400))
                }
            }
        }
        HeartsBurst(clock)
    }
}

@Composable
private fun StatCell(value: String, label: String, modifier: Modifier) {
    Column(
        modifier
            .border(2.dp, RecapColors.Ink, RoundedCornerShape(20.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        RText(value, recapStyle(30f, color = RecapColors.Ink, letterSpacingEm = -0.04f, lineHeight = 1.1f), maxLines = 1, softWrap = false)
        RText(label, recapStyle(12f, FontWeight.Bold, RecapColors.Ink, lineHeight = 1.15f))
    }
}

@Composable
private fun HeartsBurst(clock: RecapClock) {
    val particles = remember {
        val emojis = listOf("❤️", "💖", "✨", "🔥")
        List(22) { index ->
            HeartParticle(
                emoji = emojis[index % 4],
                dx = Random.nextFloat() * 320f - 160f,
                dy = -(Random.nextFloat() * 260f + 40f),
                rotation = Random.nextFloat() * 90f - 45f,
                delay = 1000 + (Random.nextFloat() * 400f).toInt(),
            )
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val originX = maxWidth * 0.62f
        val originY = maxHeight * 0.30f
        particles.forEach { heart ->
            RText(
                heart.emoji,
                TextStyle(fontSize = recapStyle(26f).fontSize),
                Modifier
                    .offset(originX, originY)
                    .graphicsLayer {
                        val started = clock.ms >= heart.delay
                        val p = clock.progress(heart.delay, 1600)
                        val e = OutEasing.transform(p)
                        alpha = if (started) 1f - p else 0f
                        translationX = heart.dx.dp.toPx() * e
                        translationY = heart.dy.dp.toPx() * e
                        val s = 0.4f + 0.9f * e
                        scaleX = s
                        scaleY = s
                        rotationZ = heart.rotation * e
                    },
            )
        }
    }
}

// MARK: - 6 · Echoes

@Composable
private fun EchoesSlide(recap: YearRecap, clock: RecapClock, locale: Locale) {
    Box(
        Modifier
            .fillMaxSize()
            .drawBehind {
                drawRect(
                    Brush.radialGradient(
                        0f to RecapColors.Teal,
                        0.7f to RecapColors.Blue,
                        1f to Color(0xFF0A1A5C),
                        center = Offset(size.width * 0.5f, size.height * 0.4f),
                        radius = size.height * 0.85f,
                    ),
                )
            }
            .recapGrain(clock),
    ) {
        RecapPad(horizontalAlignment = Alignment.CenterHorizontally) {
            RecapKicker(stringResource(R.string.year_recap_echoes_kicker), Color.White, Modifier.rise(clock), TextAlign.Center)
            RText(
                stringResource(R.string.year_recap_echoes_title),
                recapStyle(52f, letterSpacingEm = -0.04f, lineHeight = 0.9f, align = TextAlign.Center),
                Modifier.rise(clock, 150),
            )
            Box(
                Modifier
                    .padding(top = 36.dp, bottom = 18.dp)
                    .size(250.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    repeat(3) { ring ->
                        val delay = ring * 850L
                        if (clock.ms >= delay) {
                            val t = ((clock.ms - delay) % 2600L) / 2600f
                            val e = InOutEasing.transform(t)
                            val scale = 0.35f + e
                            drawCircle(
                                color = Color.White.copy(alpha = 0.75f * (1f - e)),
                                radius = size.minDimension / 2f * scale - 1.5.dp.toPx(),
                                style = Stroke(width = 3.dp.toPx()),
                            )
                        }
                    }
                }
                RText(
                    RecapFormat.number(recap.echoes.count, locale),
                    recapStyle(150f, letterSpacingEm = -0.06f, lineHeight = 1f),
                    Modifier.pop(clock, 400),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            val places = recap.echoes.places.take(2).joinToString(", ")
            if (places.isNotBlank()) {
                RText(places, recapStyle(40f, serif = true, lineHeight = 1f, align = TextAlign.Center), Modifier.rise(clock, 700), maxLines = 2)
            }
            Spacer(Modifier.weight(1f))
            RText(
                stringResource(R.string.year_recap_echoes_hint),
                recapStyle(15f, FontWeight.SemiBold, Color.White.copy(alpha = 0.9f), lineHeight = 1.35f, align = TextAlign.Center),
                Modifier.rise(clock, 1000),
            )
        }
    }
}

// MARK: - Banda sonora (entre Echoes y Personalidad)

@Composable
private fun SoundtrackSlide(recap: YearRecap, clock: RecapClock) {
    val song = recap.stories.topSong ?: return
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Orange)
            .recapGrain(clock),
    ) {
        RecapPad(horizontalAlignment = Alignment.CenterHorizontally) {
            RecapKicker(stringResource(R.string.year_recap_song_kicker), RecapColors.Ink, Modifier.rise(clock), TextAlign.Center)
            Spacer(Modifier.weight(1f))
            Box(
                Modifier
                    .size(260.dp)
                    .pop(clock, 200),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { rotationZ = (clock.ms % 4000L) / 4000f * 360f },
                ) {
                    drawCircle(RecapColors.Ink)
                    val maxR = size.minDimension / 2f
                    var r = maxR * 0.94f
                    while (r > maxR * 0.46f) {
                        drawCircle(Color.White.copy(alpha = 0.07f), radius = r, style = Stroke(width = 1.dp.toPx()))
                        r -= 6.dp.toPx()
                    }
                    // Reflejo para que se note el giro.
                    rotate(35f) {
                        drawArc(
                            color = Color.White.copy(alpha = 0.12f),
                            startAngle = -20f,
                            sweepAngle = 40f,
                            useCenter = true,
                        )
                    }
                }
                Box(
                    Modifier
                        .size(112.dp)
                        .graphicsLayer { rotationZ = (clock.ms % 4000L) / 4000f * 360f }
                        .clip(CircleShape)
                        .background(RecapColors.Pink),
                ) {
                    if (!song.artworkURL.isNullOrBlank()) {
                        AsyncImage(
                            model = song.artworkURL,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Box(
                    Modifier
                        .size(14.dp)
                        .background(RecapColors.Orange, CircleShape),
                )
            }
            RText(
                song.title,
                recapStyle(44f, color = RecapColors.Ink, letterSpacingEm = -0.04f, lineHeight = 0.92f, align = TextAlign.Center),
                Modifier
                    .padding(top = 28.dp)
                    .rise(clock, 600),
                maxLines = 2,
            )
            if (!song.artist.isNullOrBlank()) {
                RText(
                    song.artist,
                    recapStyle(30f, color = RecapColors.Ink, serif = true, lineHeight = 1.05f, align = TextAlign.Center),
                    Modifier
                        .padding(top = 6.dp)
                        .rise(clock, 750),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.weight(1f))
            if (song.count > 0) {
                RText(
                    pluralStringResource(R.plurals.year_recap_song_count, song.count, song.count),
                    recapStyle(15f, FontWeight.Bold),
                    Modifier
                        .rise(clock, 1000)
                        .background(RecapColors.Ink, RoundedCornerShape(99.dp))
                        .padding(horizontal = 16.dp, vertical = 9.dp),
                )
            }
        }
    }
}

// MARK: - 7 · Personalidad

@Composable
private fun PersonalitySlide(recap: YearRecap, clock: RecapClock, locale: Locale, onShare: () -> Unit) {
    val showBack by remember(clock) { derivedStateOf { FlipEasing.transform(clock.progress(500, 1300)) < 0.5f } }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink)
            .recapGrain(clock),
    ) {
        val cardScale = ((maxHeight.value - 300f) / 470f).coerceIn(0.62f, 1f)
        RecapPad(horizontalAlignment = Alignment.CenterHorizontally) {
            RText(
                accentText(
                    stringResource(R.string.year_recap_personality_kicker).uppercase(locale),
                    14f,
                    accentColor = RecapColors.Lime,
                    accentSerif = false,
                ),
                recapStyle(14f, FontWeight.Bold, letterSpacingEm = 0.14f, align = TextAlign.Center),
                Modifier.rise(clock),
            )
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(300.dp * cardScale, 470.dp * cardScale), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .requiredSize(300.dp, 470.dp)
                        .graphicsLayer {
                            val e = FlipEasing.transform(clock.progress(500, 1300))
                            rotationY = 180f * (1f - e)
                            val s = (0.9f + 0.1f * e) * cardScale
                            scaleX = s
                            scaleY = s
                            cameraDistance = 12f * density
                        },
                ) {
                    if (showBack) {
                        PersonalityCardBack(Modifier.graphicsLayer { rotationY = 180f })
                    } else {
                        PersonalityCardFront(recap, locale, clock)
                    }
                }
            }
            Box(
                Modifier
                    .padding(top = 22.dp)
                    .rise(clock, 1800)
                    .background(RecapColors.Lime, RoundedCornerShape(99.dp))
                    .clickable(interactionSource = null, indication = null, onClick = onShare)
                    .padding(horizontal = 22.dp, vertical = 14.dp),
            ) {
                RText(stringResource(R.string.year_recap_personality_share), recapStyle(16f, color = RecapColors.Ink))
            }
            Spacer(Modifier.weight(1f))
        }
    }
}

/** Cara trasera: rayas moradas a 45° + isotipo. */
@Composable
internal fun PersonalityCardBack(modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(300.dp, 470.dp)
            .clip(RoundedCornerShape(28.dp))
            .drawBehind {
                val step = 36.dp.toPx() / 1.4142f
                drawRect(
                    Brush.linearGradient(
                        0f to RecapColors.Purple,
                        0.5f to RecapColors.Purple,
                        0.5f to Color(0xFF5420D6),
                        1f to Color(0xFF5420D6),
                        start = Offset.Zero,
                        end = Offset(step, -step),
                        tileMode = TileMode.Repeated,
                    ),
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.moments_mark),
            contentDescription = null,
            modifier = Modifier
                .width(120.dp)
                .graphicsLayer { alpha = 0.9f },
        )
    }
}

/** Cara delantera: degradado, brillo holográfico girando y nombre ajustado al ancho. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PersonalityCardFront(recap: YearRecap, locale: Locale, clock: RecapClock?, modifier: Modifier = Modifier) {
    val persona = RecapPersonality.from(recap.personality)
    val name = stringResource(persona.nameRes).uppercase(locale)
    val description = if (persona == RecapPersonality.Storyteller) {
        stringResource(persona.descriptionRes, recap.stories.count)
    } else {
        stringResource(persona.descriptionRes)
    }
    val traits = buildList {
        add(pluralStringResource(R.plurals.year_recap_trait_stories, recap.stories.count, recap.stories.count))
        add(pluralStringResource(R.plurals.year_recap_trait_chains, recap.stories.chains, recap.stories.chains))
        val weekday = recap.activeWeekday
        val hour = recap.activeHour
        if (weekday != null && hour != null) {
            add("${RecapFormat.weekdayName(weekday, locale)} · ${RecapFormat.hour(hour, locale)}")
        }
        recap.places.top.firstOrNull()?.name?.let { add(it) }
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val nameSize = remember(name, density) {
        // Ancho útil dentro de la carta (300 − 2 × 24 de padding) con margen.
        val maxWidth = with(density) { 236.dp.toPx() }
        var size = 40f
        while (size > 18f) {
            val width = measurer.measure(name, recapStyle(size, letterSpacingEm = -0.04f, lineHeight = 0.9f)).size.width
            if (width <= maxWidth) break
            size -= 1f
        }
        size
    }
    Box(
        modifier
            .size(300.dp, 470.dp)
            .clip(RoundedCornerShape(28.dp))
            .drawBehind {
                // `linear-gradient(150deg, …)`
                val rad = Math.toRadians(150.0)
                val dir = Offset(sin(rad).toFloat(), -cos(rad).toFloat())
                val length = abs(size.width * dir.x) + abs(size.height * dir.y)
                val c = Offset(size.width / 2f, size.height / 2f)
                drawRect(
                    Brush.linearGradient(
                        0f to Color(0xFF2A0F5C),
                        0.4f to Color(0xFF7A3CFF),
                        0.75f to RecapColors.Pink,
                        1f to Color(0xFFFFB547),
                        start = c - dir * (length / 2f),
                        end = c + dir * (length / 2f),
                    ),
                )
            }
            .drawWithContent {
                drawContent()
                // `.front::before`: cono de brillo en overlay, 5 s por vuelta.
                val angle = ((clock?.ms ?: 1200L) % 5000L) / 5000f * 360f
                rotate(angle) {
                    val extra = max(size.width, size.height) * 0.6f
                    drawRect(
                        Brush.sweepGradient(
                            0f to Color.Transparent,
                            0.40f to Color.Transparent,
                            0.48f to Color.White.copy(alpha = 0.45f),
                            0.56f to Color.Transparent,
                            1f to Color.Transparent,
                            center = center,
                        ),
                        topLeft = Offset(-extra, -extra),
                        size = Size(size.width + extra * 2, size.height + extra * 2),
                        blendMode = BlendMode.Overlay,
                    )
                }
            },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RText(
                persona.emoji,
                TextStyle(fontSize = recapStyle(110f).fontSize, textAlign = TextAlign.Center),
                Modifier.padding(top = 22.dp),
            )
            RText(
                name,
                recapStyle(nameSize, letterSpacingEm = -0.04f, lineHeight = 0.9f, align = TextAlign.Center),
                Modifier.padding(top = 10.dp),
                maxLines = 1,
                softWrap = false,
            )
            RText(
                description,
                recapStyle(15f, FontWeight.SemiBold, Color.White.copy(alpha = 0.95f), lineHeight = 1.3f, align = TextAlign.Center),
                Modifier.padding(top = 12.dp),
            )
            Spacer(Modifier.weight(1f))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                traits.forEach { trait ->
                    RText(
                        trait,
                        recapStyle(12f),
                        Modifier
                            .background(Color.Black.copy(alpha = 0.28f), RoundedCornerShape(99.dp))
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// MARK: - 8 · Tarjeta final

@Composable
private fun FinalSlide(
    recap: YearRecap,
    clock: RecapClock,
    locale: Locale,
    onShare: () -> Unit,
    onMore: () -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Ink),
    ) {
        RecapMesh(clock, Modifier.fillMaxSize())
        RecapPad {
            RecapKicker(
                stringResource(R.string.year_recap_final_kicker),
                Color.White,
                Modifier
                    .fillMaxWidth()
                    .rise(clock),
                TextAlign.Center,
            )
            RecapSummaryCard(
                recap = recap,
                locale = locale,
                avatar = null,
                modifier = Modifier
                    .padding(top = 12.dp)
                    .pop(clock, 200),
            )
            Spacer(Modifier.weight(1f))
            Box(
                Modifier
                    .fillMaxWidth()
                    .rise(clock, 800)
                    .background(Color.White, RoundedCornerShape(99.dp))
                    .clickable(interactionSource = null, indication = null, onClick = onShare)
                    .padding(17.dp),
                contentAlignment = Alignment.Center,
            ) {
                RText(stringResource(R.string.year_recap_share_stories), recapStyle(17f, color = RecapColors.Ink))
            }
            RText(
                stringResource(R.string.year_recap_share_more),
                recapStyle(14f, FontWeight.Bold, Color.White.copy(alpha = 0.85f), align = TextAlign.Center),
                Modifier
                    .fillMaxWidth()
                    .rise(clock, 950)
                    .clickable(interactionSource = null, indication = null, onClick = onMore)
                    .padding(top = 10.dp, bottom = 4.dp),
            )
        }
    }
}

/** `.mesh`: cuatro manchas radiales difuminadas que giran y escalan (10 s, alternate). */
@Composable
internal fun RecapMesh(clock: RecapClock?, modifier: Modifier = Modifier) {
    Canvas(
        modifier
            .graphicsLayer {
                val raw = ((clock?.ms ?: 0L) % 20_000L) / 10_000f
                val f = if (raw <= 1f) raw else 2f - raw
                val e = InOutEasing.transform(f)
                rotationZ = 25f * e
                val s = 1f + 0.15f * e
                scaleX = s
                scaleY = s
            }
            .blur(30.dp, androidx.compose.ui.draw.BlurredEdgeTreatment.Unbounded),
    ) {
        val w = size.width * 1.6f
        val h = size.height * 1.6f
        val ox = -size.width * 0.3f
        val oy = -size.height * 0.3f
        fun blob(x: Float, y: Float, r: Float, color: Color) {
            val c = Offset(ox + w * x, oy + h * y)
            val radius = r * (w + h) / 2f
            drawCircle(
                Brush.radialGradient(0f to color, 0.7f to color.copy(alpha = 0f), center = c, radius = radius),
                radius = radius,
                center = c,
            )
        }
        blob(0.2f, 0.3f, 0.4f, RecapColors.Pink)
        blob(0.8f, 0.2f, 0.4f, RecapColors.Purple)
        blob(0.6f, 0.8f, 0.45f, RecapColors.Orange)
        blob(0.2f, 0.85f, 0.35f, RecapColors.Lime)
    }
}

/**
 * `.card` de la tarjeta final. Solo datos propios: sin nombres ni fotos de otras personas.
 * [avatar] precargado se usa al renderizar la imagen para compartir.
 */
@Composable
internal fun RecapSummaryCard(recap: YearRecap, locale: Locale, avatar: ImageBitmap?, modifier: Modifier = Modifier) {
    val persona = RecapPersonality.from(recap.personality)
    val month = recap.topMonth?.let { RecapFormat.monthName(it, locale) } ?: "—"
    val place = recap.places.top.firstOrNull()?.name ?: "—"
    Column(
        modifier
            .fillMaxWidth()
            .shadow(30.dp, RoundedCornerShape(30.dp), ambientColor = Color.Black.copy(0.45f), spotColor = Color.Black.copy(0.45f))
            .background(RecapColors.Cream, RoundedCornerShape(30.dp))
            .padding(22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(
                painter = painterResource(R.drawable.login_logo_wordmark),
                contentDescription = "Moments",
                colorFilter = ColorFilter.tint(RecapColors.Ink),
                modifier = Modifier.height(22.dp),
                contentScale = ContentScale.FillHeight,
            )
            Spacer(Modifier.weight(1f))
            RText(recap.year.toString(), recapStyle(13f, color = RecapColors.Ink))
        }
        RText(
            accentText(stringResource(R.string.year_recap_final_title), 44f, accentColor = RecapColors.Pink),
            recapStyle(44f, color = RecapColors.Ink, letterSpacingEm = -0.05f, lineHeight = 0.88f),
            Modifier.padding(top = 14.dp),
        )
        Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SummaryRow(
                SummaryCellData(RecapFormat.number(recap.moments.count, locale), stringResource(R.string.year_recap_final_moments), RecapColors.Lime),
                SummaryCellData(RecapFormat.number(recap.stories.count, locale), stringResource(R.string.year_recap_final_stories)),
            )
            SummaryRow(
                SummaryCellData(RecapFormat.number(recap.activeDays, locale), stringResource(R.string.year_recap_final_days)),
                SummaryCellData(month, stringResource(R.string.year_recap_final_month), RecapColors.Purple, Color.White, small = true),
            )
            SummaryRow(
                SummaryCellData(place, stringResource(R.string.year_recap_final_place), small = true),
                SummaryCellData("${persona.emoji} ${stringResource(persona.nameRes)}", stringResource(R.string.year_recap_final_personality), small = true),
            )
        }
        Row(
            Modifier.padding(top = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            RecapOwnAvatar(recap.profileImageURL, Modifier.size(34.dp), preloaded = avatar)
            RText(handle(recap.username), recapStyle(15f, color = RecapColors.Ink), Modifier.weight(1f), maxLines = 1)
            RText("momentsapp.app", recapStyle(12f, color = RecapColors.Ink.copy(alpha = 0.55f)))
        }
    }
}

private data class SummaryCellData(
    val value: String,
    val label: String,
    val background: Color = Color(0xFFEFEEE9),
    val color: Color = RecapColors.Ink,
    val small: Boolean = false,
)

@Composable
private fun SummaryRow(left: SummaryCellData, right: SummaryCellData) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SummaryCell(left, Modifier.weight(1f).fillMaxHeight())
        SummaryCell(right, Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
private fun SummaryCell(data: SummaryCellData, modifier: Modifier) {
    Column(
        modifier
            .background(data.background, RoundedCornerShape(18.dp))
            .padding(horizontal = 12.dp, vertical = 11.dp),
    ) {
        RText(
            data.value,
            if (data.small) {
                recapStyle(19f, color = data.color, letterSpacingEm = -0.05f, lineHeight = 1.05f)
            } else {
                recapStyle(30f, color = data.color, letterSpacingEm = -0.05f, lineHeight = 0.95f)
            },
            maxLines = 2,
        )
        RText(
            data.label,
            recapStyle(12f, FontWeight.Bold, data.color.copy(alpha = 0.8f)),
            Modifier.padding(top = 2.dp),
            maxLines = 1,
        )
    }
}

// MARK: - Versión corta (`isLight`)

@Composable
private fun JustStartedSlide(recap: YearRecap, clock: RecapClock) {
    Box(
        Modifier
            .fillMaxSize()
            .background(RecapColors.Purple)
            .recapGrain(clock),
    ) {
        RecapPad {
            RecapKicker(stringResource(R.string.year_recap_chrome_title, recap.year), RecapColors.Lime, Modifier.rise(clock))
            Spacer(Modifier.weight(1f))
            RText(
                accentText(stringResource(R.string.year_recap_light_title), 56f, 60f, RecapColors.Lime),
                recapStyle(56f, letterSpacingEm = -0.045f, lineHeight = 0.9f),
                Modifier.rise(clock, 200),
            )
            RText(
                stringResource(R.string.year_recap_light_body),
                recapStyle(17f, FontWeight.SemiBold, Color.White.copy(alpha = 0.9f), lineHeight = 1.3f),
                Modifier
                    .padding(top = 18.dp)
                    .rise(clock, 450),
            )
            Spacer(Modifier.weight(1f))
        }
        RecapStickerCircle(
            color = RecapColors.Lime,
            size = 120.dp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = LocalRecapInsets.current.top + 150.dp, end = 26.dp)
                .pop(clock, 800, baseRotation = 12f),
        ) {
            RText("✨", TextStyle(fontSize = recapStyle(54f).fontSize))
        }
    }
}

/** Ocupa los toques sin consumirlos: lo que haya debajo (el mapa) no los recibe. */
internal fun Modifier.recapTouchShield(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) awaitPointerEvent()
    }
}
