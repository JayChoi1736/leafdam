package app.leafdam.chatgpt

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.MaterialTheme
import app.leafdam.ActionButton
import app.leafdam.AppClock
import app.leafdam.AppText
import app.leafdam.BackButton
import app.leafdam.ButtonStyle
import app.leafdam.Dimens
import app.leafdam.LabeledField
import app.leafdam.Navigator
import app.leafdam.PhotoView
import app.leafdam.Screen
import app.leafdam.ScreenColumn
import app.leafdam.Section
import app.leafdam.TextRole
import app.leafdam.Title
import app.leafdam.Today
import app.leafdam.data.GrowthPhotos
import app.leafdam.data.GrowthRepository
import app.leafdam.ui.MESSAGE_SAVE_FAILED
import app.leafdam.ui.formatEpochDay
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.decodeToImageBitmap

internal const val REFERENCE_ONLY = "AI가 쓴 참고 의견이에요. 진단이 아니고 틀릴 수 있어요."
private const val PHOTO_NOT_READ = "사진을 읽지 못했어요. 다른 사진을 골라 주세요."

/** What [readRecords] found; [records] is null when the active account has no such plant. */
private class Loaded(val records: PlantRecords?)

/**
 * "증상 살펴보기" for one plant (docs/chatgpt-symptom.md): pick photos and add a few words, see exactly what goes to
 * OpenAI, agree, read the answer, compare it with the answer without records, keep it as a growth record. Without a
 * connection it only explains and leads to "ChatGPT 연결". Nothing is sent before "동의하고 보내기".
 */
@Composable
internal fun SymptomScreen(
    plantId: Long,
    chatGpt: ChatGpt,
    readRecords: suspend () -> PlantRecords?,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    refreshKey: Int,
    today: Today,
    navigator: Navigator,
) {
    val connection by chatGpt.connection.collectAsState()
    val check = remember(plantId, chatGpt) { chatGpt.check(plantId) }
    // Turning the phone rebuilds this screen with the same check; leaving it for good drops the photos and answers.
    DisposableEffect(check) {
        onDispose { if (navigator.stack.none { it == Screen.Symptom(plantId) }) chatGpt.closeCheck() }
    }
    val loaded = produceState<Loaded?>(null, plantId, refreshKey) { value = Loaded(readRecords()) }.value ?: return
    val records = loaded.records
    ScreenColumn {
        if (records == null) {
            Title("식물을 찾을 수 없어요")
            BackButton("돌아가기", navigator, style = ButtonStyle.Filled)
            return@ScreenColumn
        }
        val stage = check.stage
        Title(if (stage is Stage.Review) "보내기 전에 확인해 주세요" else "증상 살펴보기")
        AppText(records.plant.name, Modifier.testTag("symptom-plant"), TextRole.Strong)
        TestServerNotice(chatGpt)
        when {
            stage is Stage.Sending -> {
                AppText("ChatGPT가 살펴보고 있어요. 1~2분 걸릴 수 있으니 앱을 켜 둔 채 기다려 주세요.", Modifier.testTag("symptom-sending"))
                ActionButton("그만두기", "symptom-cancel", style = ButtonStyle.Outlined) { check.cancel() }
            }
            stage is Stage.Answered -> Answers(check, chatGpt, growth, photos, clock, today, navigator)
            connection == Connection.Loading -> Unit
            connection !is Connection.Connected -> {
                (connection as? Connection.NotConnected)?.problem?.let { ProblemText(it) }
                AppText(CHATGPT_ABOUT, Modifier.testTag("symptom-not-connected"))
                AppText("지금은 ChatGPT가 연결되어 있지 않아요. 연결하기 전에는 아무것도 보내지 않아요.", role = TextRole.Supporting)
                ActionButton("ChatGPT 연결하러 가기", "symptom-connect", style = ButtonStyle.Filled) { navigator.open(Screen.ChatGpt) }
            }
            stage is Stage.Review -> Review(check, stage)
            else -> Draft(check, chatGpt, records, photos, today)
        }
        BackButton("식물로 돌아가기", navigator)
    }
}

@Composable
private fun Draft(check: SymptomCheck, chatGpt: ChatGpt, records: PlantRecords, photos: GrowthPhotos, today: Today) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var choosingModel by remember { mutableStateOf(false) }
    LaunchedEffect(check) { check.loadModels() }

    /** Prepares one photo at a time; a second tap waits its turn by being dropped. */
    fun prepare(growthPhotoId: String?, read: suspend () -> Photo?) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            val photo = read()
            if (photo == null) message = PHOTO_NOT_READ else check.add(photo, growthPhotoId)
            busy = false
        }
    }

    val pick = photos.rememberPicker { uri -> if (uri != null) prepare(null) { chatGpt.photoFrom(uri, today.epochDay) } }

    AppText("사진과 돌봄 기록을 ChatGPT에 보내 가능한 원인을 물어봐요. $REFERENCE_ONLY", role = TextRole.Supporting)
    Section("사진 ${check.photos.size}/$MAX_PHOTOS", "1장 이상 골라 주세요. 잎 앞뒤와 전체 모습이 함께 있으면 좋아요.")
    check.photos.forEachIndexed { index, picked ->
        SentPhoto(picked.photo, "고른 사진 ${index + 1}", "symptom-photo-$index")
        if (picked.growthPhotoId == null) {
            LabeledField("사진 ${index + 1} 날짜 (연-월-일)", picked.dateText, "symptom-photo-date-$index", picked.dateError) { check.setDate(index, it) }
        } else {
            AppText("${picked.dateText} 성장 사진")
        }
        ActionButton("이 사진 빼기", "symptom-photo-remove-$index", description = "사진 ${index + 1} 빼기") { check.remove(index) }
    }
    message?.let { AppText(it, Modifier.testTag("symptom-message"), TextRole.Error) }
    val room = check.photos.size < MAX_PHOTOS
    if (room) {
        ActionButton("새 사진 추가", "symptom-add-photo", enabled = !busy, style = ButtonStyle.Outlined) { pick() }
        val unused = records.growth.filter { record -> record.photo != null && check.photos.none { it.growthPhotoId == record.photo.id } }
        if (unused.isNotEmpty()) {
            ActionButton(if (choosing) "성장 사진 접기" else "성장 사진에서 고르기", "symptom-growth-photos", style = ButtonStyle.Outlined) { choosing = !choosing }
        }
        if (choosing) {
            unused.forEach { record ->
                val photo = record.photo ?: return@forEach
                val day = formatEpochDay(record.epochDay)
                PhotoView(photos, photo.id, "$day 성장 사진", "symptom-growth-${photo.id}")
                ActionButton("$day 사진 쓰기", "symptom-use-${photo.id}", enabled = !busy) {
                    prepare(photo.id) { photos.read(photo.id)?.let { chatGpt.photoFrom(it, record.epochDay) } }
                }
            }
        }
    }

    Section("식물에 대해", "모르면 비워 두어도 돼요. 이번 질문에만 쓰고 저장하지 않아요.")
    LabeledField("식물 종류", check.typed.kind, "symptom-kind", null) { check.typed = check.typed.copy(kind = it.take(MAX_TYPED_LENGTH)) }
    LabeledField("빛 (예: 남향 창가, 하루 4시간)", check.typed.light, "symptom-light", null) { check.typed = check.typed.copy(light = it.take(MAX_TYPED_LENGTH)) }
    LabeledField("흙과 화분 (예: 배양토, 토분)", check.typed.soil, "symptom-soil", null) { check.typed = check.typed.copy(soil = it.take(MAX_TYPED_LENGTH)) }

    Section("ChatGPT 요금제 사용 중", "답을 받을 때마다 ChatGPT 요금제의 사용량을 써요.")
    val failure = check.modelFailure
    if (failure != null) {
        ProblemText(failure, "symptom-model-problem")
        ActionButton("모델 목록 다시 받기", "symptom-models-again", style = ButtonStyle.Outlined) { check.loadModels() }
    } else {
        AppText("모델: ${check.model?.name ?: "불러오는 중"}", Modifier.testTag("symptom-model"))
        if (check.models.size > 1) {
            ActionButton(if (choosingModel) "모델 접기" else "모델 바꾸기", "symptom-change-model") { choosingModel = !choosingModel }
        }
        if (choosingModel) {
            check.models.forEach { model ->
                ActionButton(
                    model.name + if (model.takesImages == false) " (사진을 볼 수 없음)" else "",
                    "symptom-model-${model.slug}",
                    enabled = model.takesImages != false,
                    selected = model == check.model,
                ) {
                    check.model = model
                    choosingModel = false
                }
            }
        }
    }
    UsageButton(ButtonStyle.Text)
    ActionButton("보낼 내용 확인하기", "symptom-review", enabled = check.photos.isNotEmpty() && check.model != null && !busy, style = ButtonStyle.Filled) {
        check.review(factsOf(records, check.typed, today.zone), today.epochDay)
    }
}

/** The consent screen. It is drawn from [Stage.Review.question] itself, the object that is sent. */
@Composable
private fun Review(check: SymptomCheck, stage: Stage.Review) {
    var showInstructions by remember { mutableStateOf(false) }
    val question = stage.question
    AppText("아래 내용만 OpenAI(ChatGPT)로 보내요. 보내고 싶지 않은 것은 빼 주세요.")
    if (stage.offered.isEmpty()) AppText("비교하려고 사진만 보내요. 기록과 입력한 내용은 보내지 않아요.", Modifier.testTag("symptom-photos-only"), TextRole.Strong)
    question.photos.forEachIndexed { index, photo -> SentPhoto(photo, "보낼 사진 ${index + 1}", "symptom-send-photo-$index") }
    AppText("사진은 줄이고 위치 같은 촬영 정보를 지웠어요.", role = TextRole.Supporting)
    question.disclosures().forEach { item ->
        Section(item.label)
        item.lines.forEach { AppText(it) }
        item.part?.let { part -> ActionButton("${item.label} 빼기", "symptom-off-${part.key}") { check.switch(part) } }
    }
    val left = stage.offered.map { it.part }.filter { part -> question.facts.none { it.part == part } }
    if (left.isNotEmpty()) {
        Section("보내지 않는 것")
        left.forEach { part -> ActionButton("${part.label} 다시 넣기", "symptom-on-${part.key}") { check.switch(part) } }
    }
    Section("앱이 함께 보내는 것")
    AppText("답하는 방법을 적은 고정 지시문, 앱 이름과 버전, ChatGPT 로그인 확인용 토큰")
    ActionButton(if (showInstructions) "지시문 접기" else "지시문 보기", "symptom-instructions") { showInstructions = !showInstructions }
    if (showInstructions) AppText(INSTRUCTIONS, Modifier.testTag("symptom-instructions-text"), TextRole.Supporting)
    ActionButton("동의하고 보내기", "symptom-send", style = ButtonStyle.Filled) { check.send() }
    ActionButton("고치기", "symptom-edit", style = ButtonStyle.Outlined) { check.edit() }
}

@Composable
private fun Answers(
    check: SymptomCheck,
    chatGpt: ChatGpt,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    today: Today,
    navigator: Navigator,
) {
    val runs = check.runs
    AppText(REFERENCE_ONLY, Modifier.testTag("symptom-reference"), TextRole.Supporting)
    runs.forEachIndexed { index, run ->
        Section(run.title, "${run.question.model.name} · 사진 ${run.question.photos.size}장")
        when (val result = run.result) {
            is Run.Result.Failed -> {
                val problem = result.failure.problem
                ProblemText(result.failure, "symptom-problem-$index")
                if (problem == Problem.USAGE_LIMIT) UsageButton(ButtonStyle.Filled)
                if (problem == Problem.REVOKED || problem == Problem.NO_PLAN_PERMISSION) {
                    ActionButton("ChatGPT 연결 열기", "symptom-connect", style = ButtonStyle.Filled) { navigator.open(Screen.ChatGpt) }
                }
                ActionButton("보낼 내용 다시 확인하기", "symptom-again-$index", style = ButtonStyle.Outlined) { check.again(run) }
            }
            is Run.Result.Answered -> {
                AnswerText(result.reply.answer, "symptom-answer-$index")
                SaveButton(check, run, index, growth, photos, clock, today)
            }
        }
    }
    if (runs.size == 1 && runs[0].result is Run.Result.Answered) {
        val photosOnly = runs[0].question.photosOnly
        Section("비교해 보기", if (photosOnly) "같은 사진에 기록을 더해 한 번 더 물어봐요." else "같은 사진을 기록 없이 한 번 더 물어봐요. 기록이 답을 얼마나 바꾸는지 볼 수 있어요.")
        ActionButton(if (photosOnly) "기록도 보내 비교하기" else "사진만 보내 비교하기", "symptom-compare", style = ButtonStyle.Outlined) { check.compare() }
    }
    Section("결과 나누기")
    CopyReportButton(chatGpt, runs)
    ActionButton("사진과 내용 고쳐 새로 묻기", "symptom-edit") { check.edit() }
}

@Composable
private fun AnswerText(answer: Answer, tag: String) {
    when (answer) {
        is Answer.Unstructured -> AppText(answer.text, Modifier.testTag(tag))
        is Answer.Checked -> {
            AppText(answer.verdict.label, Modifier.testTag(tag), TextRole.Strong)
            if (answer.summary.isNotEmpty()) AppText(answer.summary)
            answer.causes.forEachIndexed { index, cause ->
                AppText("가능한 원인 ${index + 1}. ${cause.name}", Modifier.testTag("$tag-cause-$index"), TextRole.Strong)
                AppText("확신 정도: ${cause.confidence.label}")
                Lines("사진에서", cause.fromPhotos)
                Lines("기록에서", cause.fromRecords)
            }
            Lines("더 확인할 것", answer.checkNext)
            Lines("지금 할 일", answer.doNow)
            Lines("모자란 정보나 사진", answer.missing)
        }
    }
    answer.notes.forEach { AppText(it.text, Modifier.testTag("$tag-note-${it.name}"), TextRole.Error) }
}

@Composable
private fun Lines(title: String, lines: List<String>) {
    if (lines.isEmpty()) return
    AppText(title, role = TextRole.Supporting)
    lines.forEach { AppText("· $it") }
}

@Composable
private fun SaveButton(check: SymptomCheck, run: Run, index: Int, growth: GrowthRepository, photos: GrowthPhotos, clock: AppClock, today: Today) {
    val scope = rememberCoroutineScope()
    var saving by remember(run) { mutableStateOf(false) }
    var failed by remember(run) { mutableStateOf(false) }
    if (run in check.saved) {
        AppText("성장 기록에 저장했어요.", Modifier.testTag("symptom-saved-$index"), TextRole.Supporting)
        return
    }
    ActionButton("기록에 저장", "symptom-save-$index", enabled = !saving, style = ButtonStyle.Outlined) {
        if (saving) return@ActionButton
        saving = true
        scope.launch {
            failed = try {
                !check.save(run, growth, photos, today.epochDay, clock.nowMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                true
            }
            saving = false
        }
    }
    if (failed) AppText(MESSAGE_SAVE_FAILED, Modifier.testTag("symptom-save-failed"), TextRole.Error)
}

@Composable
private fun SentPhoto(photo: Photo, description: String, tag: String) {
    val bitmap = remember(photo.jpeg) { photo.jpeg.decodeToImageBitmap() }
    Image(bitmap, description, Modifier.size(Dimens.photo).clip(MaterialTheme.shapes.large).testTag(tag), contentScale = ContentScale.Crop)
}
