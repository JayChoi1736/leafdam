package app.leafdam.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.leafdam.resources.Res
import app.leafdam.resources.leafdam_ic_back
import app.leafdam.resources.leafdam_ic_calendar
import app.leafdam.resources.leafdam_ic_next
import app.leafdam.ui.CALENDAR_WEEKDAYS
import app.leafdam.ui.CalendarMonths
import app.leafdam.ui.DayRange
import app.leafdam.ui.QuickDay
import app.leafdam.ui.blanksBeforeFirstDay
import app.leafdam.ui.dayLabel
import app.leafdam.ui.spokenDay
import kotlin.math.ceil
import kotlinx.coroutines.launch
import kotlinx.datetime.YearMonth
import kotlinx.datetime.number

private const val WEEKS = 6

/** The calendar's side margin: seven touch targets are 336dp, the narrowest screen drawn for is 360dp. */
private val GUTTER = Spacing.md

/** 48dp in whole pixels. Rounded down it would no longer be 48dp. */
private fun Density.touchTargetPx(): Int = ceil(Dimens.touchTarget.toPx()).toInt()

/**
 * As wide as its parent, or as seven touch targets where rounding to pixels or a narrower screen
 * leaves less; it then reaches into the [GUTTER], and no further.
 */
private fun Modifier.weekWide() = layout { measurable, constraints ->
    val inside = constraints.maxWidth
    val width = (touchTargetPx() * CALENDAR_WEEKDAYS.size).coerceIn(inside, inside + 2 * GUTTER.roundToPx())
    val week = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(inside, week.height) { week.place((inside - width) / 2, 0) }
}

/** The row that shows a date in words and opens the calendar. [relative] says how far away it is. */
@Composable
internal fun DateField(
    label: String,
    epochDay: Long?,
    relative: String,
    today: Long,
    tag: String,
    error: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val interaction = remember { MutableInteractionSource() }
    val text = if (epochDay == null) "날짜 고르기" else dayLabel(epochDay, today)
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth().defaultMinSize(minHeight = 64.dp).clip(shape).background(colors.surface)
                .border(if (error == null) Dimens.hairline else Dimens.emphasis, if (error == null) colors.outline else colors.error, shape)
                .focusRing(interaction, shape)
                .clickable(interaction, ripple(), enabled = enabled, onClickLabel = "달력 열기", role = Role.Button, onClick = onClick)
                .semantics {
                    contentDescription = "$label, ${if (epochDay == null) text else spokenDay(epochDay, today)}, $relative"
                    if (error != null) error(error)
                }
                .tagged(tag).padding(horizontal = Spacing.md, vertical = Spacing.sm),
            Arrangement.spacedBy(Spacing.md),
            Alignment.CenterVertically,
        ) {
            AppIcon(Res.drawable.leafdam_ic_calendar, tint = colors.onPrimaryContainer)
            Column(Modifier.weight(1f)) {
                AppText(text, role = TextRole.Strong)
                AppText(relative, role = TextRole.Supporting)
            }
            AppIcon(Res.drawable.leafdam_ic_next, tint = colors.onSurfaceVariant)
        }
        if (error != null) AppText(error, Modifier.tagged("$tag-error").announced(), TextRole.Error)
    }
}

/**
 * Picks one day of [range]. It opens on the month of [initial], or of today without one, and marks
 * today apart from the picked day. Months turn by arrow or swipe; the month's name leads to the
 * years. [quick] days are one tap. Only [onApply] hands the day over; closing keeps the old one.
 */
@Composable
internal fun CalendarSheet(
    title: String,
    supporting: String?,
    initial: Long?,
    range: DayRange,
    today: Long,
    quick: List<QuickDay>,
    onApply: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val opensOn = initial ?: today
    val months = remember(range, opensOn) { CalendarMonths(range, opensOn) }
    var picked by rememberSaveable { mutableStateOf(initial) }
    var choosingYear by rememberSaveable { mutableStateOf(false) }
    val pager = rememberPagerState(months.pageOf(opensOn)) { months.count }
    val scope = rememberCoroutineScope()
    BottomSheet(
        title,
        "calendar",
        onDismiss,
        supporting,
        gutter = GUTTER,
        footer = { close ->
            val day = picked
            ActionButton(
                "날짜 적용",
                "calendar-apply",
                Modifier.fillMaxWidth(),
                ButtonStyle.Filled,
                enabled = day != null && day in range,
            ) { if (day != null) close { onApply(day) } }
        },
    ) {
        BackHandler(enabled = choosingYear) { choosingYear = false }
        MonthBar(
            months[pager.currentPage],
            canGoBack = !choosingYear && pager.currentPage > 0,
            canGoOn = !choosingYear && pager.currentPage < months.count - 1,
            onMonth = { step -> scope.launch { pager.animateScrollToPage(pager.currentPage + step) } },
            onYears = { choosingYear = !choosingYear },
        )
        if (choosingYear) {
            Years(months.years, months[pager.currentPage].year) { year ->
                scope.launch { pager.scrollToPage(months.pageInYear(pager.currentPage, year)) }
                choosingYear = false
            }
        } else {
            Column(Modifier.weekWide(), Arrangement.spacedBy(Spacing.md)) {
                Row(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
                    CALENDAR_WEEKDAYS.forEach {
                        AppText(it, Modifier.weight(1f), TextRole.Caption, MaterialTheme.colorScheme.onSurfaceVariant, TextAlign.Center)
                    }
                }
                HorizontalPager(pager, Modifier.fillMaxWidth()) { page ->
                    Month(months[page], picked, range, today) { picked = it }
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs),
            ) {
                quick.forEachIndexed { index, day ->
                    Chip(day.label, "calendar-quick-$index", picked == day.epochDay, enabled = day.epochDay in range) {
                        picked = day.epochDay
                        scope.launch { pager.animateScrollToPage(months.pageOf(day.epochDay)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthBar(month: YearMonth, canGoBack: Boolean, canGoOn: Boolean, onMonth: (Int) -> Unit, onYears: () -> Unit) {
    val name = "${month.year}년 ${month.month.number}월"
    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconAction(Res.drawable.leafdam_ic_back, "이전 달", "calendar-previous", enabled = canGoBack) { onMonth(-1) }
        ActionButton(name, "calendar-month", Modifier.weight(1f, fill = false), description = "$name, 연도 고르기", onClick = onYears)
        IconAction(Res.drawable.leafdam_ic_next, "다음 달", "calendar-next", enabled = canGoOn) { onMonth(1) }
    }
}

/** Always six weeks high, so the sheet does not jump from month to month. */
@Composable
private fun Month(month: YearMonth, picked: Long?, range: DayRange, today: Long, onPick: (Long) -> Unit) {
    val first = month.firstDay.toEpochDays() - month.blanksBeforeFirstDay()
    val days = month.firstDay.toEpochDays()..month.lastDay.toEpochDays()
    val target = with(LocalDensity.current) { touchTargetPx().toDp() }
    Column(Modifier.fillMaxWidth()) {
        repeat(WEEKS) { week ->
            Row(Modifier.fillMaxWidth()) {
                repeat(CALENDAR_WEEKDAYS.size) { weekday ->
                    val day = first + week * CALENDAR_WEEKDAYS.size + weekday
                    Box(Modifier.weight(1f).heightIn(min = target), propagateMinConstraints = true) {
                        if (day in days) Day(day, (day - days.first + 1).toInt(), day == picked, day == today, day in range, today) { onPick(day) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Day(epochDay: Long, number: Int, picked: Boolean, isToday: Boolean, allowed: Boolean, today: Long, onPick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    val interaction = remember { MutableInteractionSource() }
    val content = when {
        picked && allowed -> colors.onPrimary
        allowed -> colors.onSurface
        else -> colors.outline
    }
    val spoken = spokenDay(epochDay, today) + (if (isToday) ", 오늘" else "") + (if (allowed) "" else ", 선택할 수 없음")
    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (picked && allowed) colors.primary else Color.Transparent)
            .then(if (isToday || (picked && !allowed)) Modifier.border(Dimens.hairline, colors.primary, shape) else Modifier)
            .focusRing(interaction, shape)
            .selectable(picked, interaction, ripple(), enabled = allowed, role = Role.Button, onClick = onPick)
            .semantics { contentDescription = spoken }
            .tagged("day-$epochDay"),
        Arrangement.Center,
        Alignment.CenterHorizontally,
    ) {
        AppText(number.toString(), role = if (allowed) TextRole.Strong else TextRole.Body, color = content)
        if (isToday) AppText("오늘", role = TextRole.Caption, color = content)
    }
}

@Composable
private fun Years(years: IntRange, shown: Int, onPick: (Int) -> Unit) {
    val columns = if (LocalDensity.current.fontScale >= Dimens.LARGE_FONT_SCALE) 2 else 3
    val state = rememberLazyGridState(((shown - years.first) / columns - 1).coerceAtLeast(0) * columns)
    LazyVerticalGrid(
        GridCells.Fixed(columns),
        Modifier.fillMaxWidth().heightIn(max = 336.dp).tagged("calendar-years"),
        state,
        contentPadding = PaddingValues(horizontal = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        items(years.last - years.first + 1) { index ->
            val year = years.first + index
            Chip("${year}년", "year-$year", picked = year == shown) { onPick(year) }
        }
    }
}
