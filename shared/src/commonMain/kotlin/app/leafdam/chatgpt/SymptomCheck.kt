package app.leafdam.chatgpt

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.leafdam.data.GrowthPhoto
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.data.GrowthSaveResult
import app.leafdam.ui.formatEpochDay
import app.leafdam.ui.parseGrowthInput
import kotlin.time.DurationUnit
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val QUESTION_TOO_LONG = "질문은 ${MAX_QUESTION_LENGTH}자까지 쓸 수 있어요."

/** A photo the user picked. [growthPhotoId] names the growth photo it was made from; null for a new one, whose date can be typed. */
data class PickedPhoto(val photo: Photo, val growthPhotoId: String?, val dateText: String, val dateError: String? = null)

sealed interface Stage {
    data object Draft : Stage

    /**
     * [question] is on the consent screen, word for word. [offered] is what the user can switch on and off. Nothing is
     * sent before [SymptomCheck.send].
     */
    class Review(val question: Question, val offered: List<Fact>) : Stage

    class Sending(val question: Question) : Stage

    /** [run] ended with an answer or a failure. */
    class Answered(val run: Run) : Stage
}

/**
 * One look at plant [plantId], from writing the question to the answer. It lives in the [ChatGpt] object and runs in
 * [scope], so turning the phone loses nothing; it is in memory only, and leaving the screen ends it.
 */
class SymptomCheck(val plantId: Long, private val chatGpt: ChatGpt, private val scope: CoroutineScope) {
    var stage by mutableStateOf<Stage>(Stage.Draft)
        private set
    var photos by mutableStateOf(emptyList<PickedPhoto>())
        private set
    var typed by mutableStateOf(Typed())

    /** The question as typed. [missing] says why it cannot go out yet. */
    var asked by mutableStateOf("")

    var models by mutableStateOf(emptyList<Model>())
        private set
    var model by mutableStateOf<Model?>(null)
    var modelFailure by mutableStateOf<Failure?>(null)
        private set

    /** The newest answer, still there while the next question is written. */
    var lastAnswer by mutableStateOf<Run?>(null)
        private set

    /** The run whose answer is a growth record now. */
    var saved by mutableStateOf<Run?>(null)
        private set

    private var facts = emptyList<Fact>()
    private var off = emptySet<Part>()
    private var today = 0L
    private var work: Job? = null

    val askedTooLong: Boolean get() = asked.trim().length > MAX_QUESTION_LENGTH

    /** What the user still has to do before "보낼 내용 확인하기"; null when nothing is left. */
    val missing: String?
        get() = when {
            asked.isBlank() -> "궁금한 점을 적으면 보낼 수 있어요."
            askedTooLong -> QUESTION_TOO_LONG
            photos.isEmpty() -> "사진을 1장 이상 고르면 보낼 수 있어요."
            else -> null
        }

    /** Asks for the account's models each time the draft is shown: the user may have connected another account. */
    fun loadModels() {
        if (work?.isActive == true) return
        modelFailure = null
        work = scope.launch {
            try {
                models = chatGpt.models()
                model = models.find { it.slug == model?.slug } ?: models.firstOrNull { it.takesImages != false } ?: models.first()
            } catch (e: Failure) {
                modelFailure = e
            }
        }
    }

    fun add(photo: Photo, growthPhotoId: String? = null) {
        if (photos.size < MAX_PHOTOS) photos = photos + PickedPhoto(photo, growthPhotoId, formatEpochDay(photo.day))
    }

    fun remove(index: Int) {
        photos = photos.filterIndexed { i, _ -> i != index }
    }

    fun setDate(index: Int, text: String) {
        photos = photos.mapIndexed { i, picked -> if (i == index) picked.copy(dateText = text, dateError = null) else picked }
    }

    /** Shows what would be sent, with everything the user has not switched off. Stays when a typed date is wrong. */
    fun review(facts: List<Fact>, today: Long) {
        val checked = photos.map { picked ->
            val result = parseGrowthInput(picked.dateText, memo = "", hasPhoto = true, todayEpochDay = today)
            val day = result.input?.epochDay
            if (day == null) picked.copy(dateError = result.dateError) else picked.copy(photo = picked.photo.on(day), dateError = null)
        }
        photos = checked
        if (missing != null || checked.any { it.dateError != null }) return
        this.facts = facts
        this.today = today
        showReview(facts)
    }

    /** Leaves [part] out of the question on the consent screen, or puts it back. */
    fun switch(part: Part) {
        val offered = (stage as? Stage.Review)?.offered ?: return
        off = if (part in off) off - part else off + part
        showReview(offered)
    }

    /** Back to the consent screen of a question that did not get an answer. */
    fun again() = showReview(facts)

    private fun showReview(offered: List<Fact>) {
        val question = Question(model ?: return, asked.trim(), photos.map { it.photo }, offered.filter { it.part !in off }, today)
        stage = Stage.Review(question, offered)
    }

    fun edit() {
        stage = Stage.Draft
    }

    fun showLastAnswer() {
        stage = Stage.Answered(lastAnswer ?: return)
    }

    /** "동의하고 보내기": sends exactly the question on the consent screen, once. */
    fun send() {
        val question = (stage as? Stage.Review)?.question ?: return
        stage = Stage.Sending(question)
        work = scope.launch {
            val started = TimeSource.Monotonic.markNow()
            val result = try {
                Run.Result.Answered(chatGpt.ask(question))
            } catch (e: Failure) {
                Run.Result.Failed(e)
            }
            val run = Run(question, started.elapsedNow().toDouble(DurationUnit.SECONDS), result)
            if (result is Run.Result.Answered) lastAnswer = run
            stage = Stage.Answered(run)
        }
    }

    fun cancel() {
        if (stage !is Stage.Sending) return
        work?.cancel()
        stage = Stage.Draft
    }

    fun close() {
        work?.cancel()
    }

    /**
     * Keeps the question and answer of [run] with its first photo as a growth record of today. Tapping again stores the
     * same record. False when the photo or the record could not be stored; then nothing is left behind.
     */
    suspend fun save(run: Run, growth: GrowthRepository, files: GrowthPhotos, today: Long, nowMillis: Long): Boolean {
        val reply = (run.result as? Run.Result.Answered)?.reply ?: return false
        val jpeg = run.question.photos.first().jpeg
        if (!files.store(run.photoId, jpeg)) return false
        val photo = GrowthPhoto(run.photoId, sourceUri = "", "image/jpeg", jpeg.size.toLong(), nowMillis)
        val memo = memoOf(run.question, reply.text)
        var stored = false
        try {
            stored = growth.save(run.recordId, plantId, today, memo, photo, nowMillis) is GrowthSaveResult.Saved
        } finally {
            if (!stored) files.delete(run.photoId)
        }
        if (stored) saved = run
        return stored
    }
}

/** Device-made id of a growth record or photo: letters, digits and '-' only, since photo ids name files. */
internal fun newRecordId(prefix: String) = "$prefix-${Uuid.random()}"
