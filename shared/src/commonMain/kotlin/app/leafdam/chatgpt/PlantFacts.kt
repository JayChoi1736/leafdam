package app.leafdam.chatgpt

import app.leafdam.data.CareCompletion
import app.leafdam.data.CareRepository
import app.leafdam.data.CareSchedule
import app.leafdam.data.CareType
import app.leafdam.data.GrowthRecord
import app.leafdam.data.GrowthRepository
import app.leafdam.data.Plant
import app.leafdam.data.PlantRepository
import app.leafdam.data.WateringEvent
import app.leafdam.data.WateringEventKind
import app.leafdam.data.WateringRepository
import app.leafdam.data.WateringSchedule
import app.leafdam.data.WateringScheduleRepository
import app.leafdam.schedule.historyDay
import app.leafdam.ui.LEGACY_DATE_NOTE
import app.leafdam.ui.formatEpochDay
import kotlinx.datetime.TimeZone

/** What can be told about the plant besides photos. [key] is its name in the request, [label] on the consent screen. */
enum class Part(internal val key: String, val label: String) {
    NAME("plant_name", "식물 이름"),
    PLACE("place", "장소"),
    KIND("plant_kind", "식물 종류"),
    LIGHT("light", "빛"),
    SOIL("soil", "흙과 화분"),
    WATERING("watering", "물주기 기록"),
    FERTILIZING("fertilizing", "비료 기록"),
    REPOTTING("repotting", "분갈이 기록"),
    MEMOS("growth_memos", "성장 메모"),
}

/** One [part] in the exact words that are sent. */
data class Fact(val part: Part, val lines: List<String>)

/** Everything the app keeps about one plant that the question can use. */
class PlantRecords(
    val plant: Plant,
    val schedule: WateringSchedule?,
    val watering: List<WateringEvent>,
    val careSchedules: List<CareSchedule>,
    val care: List<CareCompletion>,
    val growth: List<GrowthRecord>,
)

/** Reads [plantId] from the active partition; null when it has no such plant. */
internal suspend fun readPlantRecords(
    plantId: Long,
    plants: PlantRepository,
    schedules: WateringScheduleRepository,
    watering: WateringRepository,
    care: CareRepository,
    growth: GrowthRepository,
): PlantRecords? {
    val plant = plants.get(plantId) ?: return null
    return PlantRecords(
        plant,
        schedules.scheduleFor(plantId),
        watering.historyFor(plantId),
        CareType.entries.mapNotNull { care.scheduleFor(plantId, it) },
        care.historyFor(plantId),
        growth.recordsFor(plantId),
    )
}

/** What the user typed for this question only; the app keeps none of it. */
data class Typed(val kind: String = "", val light: String = "", val soil: String = "")

const val MAX_TYPED_LENGTH = 200

/** Newest entries first come first; older ones are left out, and the consent screen shows exactly what is left. */
private const val MAX_WATERING = 40
private const val MAX_CARE = 15
private const val MAX_MEMOS = 20
private const val MAX_MEMO_LENGTH = 300

/**
 * The plant as facts, in the order of [Part], without empty ones. Canceled entries are left out: the user took them
 * back. Memos saved from an earlier answer are left out too, so that an answer never counts as evidence for the next.
 */
fun factsOf(records: PlantRecords, typed: Typed, zone: TimeZone): List<Fact> = buildList {
    fun put(part: Part, lines: List<String>) = lines.map { it.trim() }.filter { it.isNotEmpty() }.let { if (it.isNotEmpty()) add(Fact(part, it)) }

    put(Part.NAME, listOf(records.plant.name))
    put(Part.PLACE, listOfNotNull(records.plant.location))
    put(Part.KIND, listOf(typed.kind.take(MAX_TYPED_LENGTH)))
    put(Part.LIGHT, listOf(typed.light.take(MAX_TYPED_LENGTH)))
    put(Part.SOIL, listOf(typed.soil.take(MAX_TYPED_LENGTH)))
    val watering = records.watering.filter { !it.isCanceled }.asReversed().take(MAX_WATERING).map { event ->
        val day = event.historyDay(zone)
        "${formatEpochDay(day.epochDay)} ${wateringLabel(event.kind)}" + if (day.isFixed) "" else " ($LEGACY_DATE_NOTE)"
    }
    put(Part.WATERING, listOfNotNull(records.schedule?.let { planLine(it.intervalDays, it.nextDueEpochDay) }) + watering)
    for (type in CareType.entries) {
        val done = records.care.filter { it.type == type && !it.isCanceled }.asReversed().take(MAX_CARE)
            .map { formatEpochDay(it.recordedDate.epochDay) + if (type == CareType.FERTILIZING) " 비료 줌" else " 분갈이함" }
        val plan = records.careSchedules.find { it.type == type }?.let { planLine(it.intervalDays, it.nextDueEpochDay) }
        put(if (type == CareType.FERTILIZING) Part.FERTILIZING else Part.REPOTTING, listOfNotNull(plan) + done)
    }
    val memos = records.growth.filter { it.memo.isNotBlank() && !it.memo.startsWith(SAVED_ANSWER_MARK) }.take(MAX_MEMOS)
        .map { "${formatEpochDay(it.epochDay)} ${it.memo.trim().let { memo -> if (memo.length > MAX_MEMO_LENGTH) memo.take(MAX_MEMO_LENGTH) + "…" else memo }}" }
    put(Part.MEMOS, memos)
}

private fun planLine(intervalDays: Int, nextDue: Long) = "계획: ${intervalDays}일마다, 다음 ${formatEpochDay(nextDue)}"

private fun wateringLabel(kind: WateringEventKind) = when (kind) {
    WateringEventKind.COMPLETED -> "물 줌"
    WateringEventKind.SNOOZED -> "물주기 하루 미룸"
    WateringEventKind.SKIPPED -> "물주기 건너뜀"
}
