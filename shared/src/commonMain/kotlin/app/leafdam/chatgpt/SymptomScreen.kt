package app.leafdam.chatgpt

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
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
import app.leafdam.Spacing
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

private const val REFERENCE_ONLY = "AI 참고 의견이며 틀릴 수 있어요."
private const val QUESTION_EXAMPLE = "예: 아래 잎이 노래졌어요. 물을 줄여야 할까요?"
private const val PHOTO_NOT_READ = "사진을 읽지 못했어요. 다른 사진을 골라 주세요."

/** What [readRecords] found; [records] is null when the active account has no such plant. */
private class Loaded(val records: PlantRecords?)

/**
 * "증상 살펴보기" for one plant (docs/chatgpt-symptom.md): write a question, add photos, see exactly what goes to
 * OpenAI, agree, read the answer as it came, keep it as a growth record. Without a connection it only explains and
 * leads to "ChatGPT 연결". Nothing is sent before "동의하고 보내기".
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
    // Turning the phone rebuilds this screen with the same check; leaving it for good drops the question, photos and answer.
    DisposableEffect(check) {
        onDispose { if (navigator.stack.none { it == Screen.Symptom(plantId) }) chatGpt.closeCheck() }
    }
    val loaded = produceState<Loaded?>(null, plantId, refreshKey) { value = Loaded(readRecords()) }.value ?: return
    val records = loaded.records
    val stage = check.stage
    // Each step starts at its top: the consent screen with the question, the answer with its beginning.
    key(stage::class.simpleName) {
        ScreenColumn {
            if (records == null) {
                Title("식물을 찾을 수 없어요")
                BackButton("돌아가기", navigator, style = ButtonStyle.Filled)
                return@ScreenColumn
            }
            Title(if (stage is Stage.Review) "보내기 전에 확인해 주세요" else "증상 살펴보기")
            AppText(records.plant.name, Modifier.testTag("symptom-plant"), TextRole.Strong)
            TestServerNotice(chatGpt)
            when {
                stage is Stage.Sending -> {
                    AppText("ChatGPT가 답을 쓰고 있어요. 1~2분 걸릴 수 있으니 앱을 켜 둔 채 기다려 주세요.", Modifier.testTag("symptom-sending"))
                    ActionButton("그만두기", "symptom-cancel", style = ButtonStyle.Outlined) { check.cancel() }
                }
                stage is Stage.Answered -> Answered(check, stage.run, chatGpt, growth, photos, clock, today, navigator)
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

    AppText("궁금한 점을 사진, 돌봄 기록과 함께 ChatGPT에 물어봐요.", role = TextRole.Supporting)
    if (check.lastAnswer != null) ActionButton("지난 답 다시 보기", "symptom-last-answer", style = ButtonStyle.Outlined) { check.showLastAnswer() }
    QuestionField(check.asked, if (check.askedTooLong) QUESTION_TOO_LONG else null) { check.asked = it }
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
    check.missing?.let { AppText(it, Modifier.testTag("symptom-missing"), TextRole.Supporting) }
    ActionButton("보낼 내용 확인하기", "symptom-review", enabled = check.missing == null && check.model != null && !busy, style = ButtonStyle.Filled) {
        check.review(factsOf(records, check.typed, today.zone), today.epochDay)
    }
}

/** The consent screen. It is drawn from [Stage.Review.question] itself, the object that is sent. */
@Composable
private fun Review(check: SymptomCheck, stage: Stage.Review) {
    var showInstructions by remember { mutableStateOf(false) }
    val question = stage.question
    AppText("아래 내용만 OpenAI(ChatGPT)로 보내요. 보내고 싶지 않은 것은 빼 주세요.")
    AppText("사진은 줄이고 위치 같은 촬영 정보를 지웠어요.", role = TextRole.Supporting)
    question.disclosures().forEachIndexed { index, item ->
        Section(item.label)
        item.photo?.let { SentPhoto(it, "보낼 ${item.label}", "symptom-send-photo") }
        item.lines.forEach { AppText(it, Modifier.testTag("symptom-send-$index")) }
        item.part?.let { part -> ActionButton("${item.label} 빼기", "symptom-off-${part.key}") { check.switch(part) } }
    }
    val left = stage.offered.map { it.part }.filter { part -> question.facts.none { it.part == part } }
    if (left.isNotEmpty()) {
        Section("보내지 않는 것")
        left.forEach { part -> ActionButton("${part.label} 다시 넣기", "symptom-on-${part.key}") { check.switch(part) } }
    }
    Section("앱이 함께 보내는 것")
    AppText("답하는 방법과 길이를 적은 고정 지시문, 앱 이름과 버전, ChatGPT 로그인 확인용 토큰")
    ActionButton(if (showInstructions) "지시문 접기" else "지시문 보기", "symptom-instructions") { showInstructions = !showInstructions }
    if (showInstructions) AppText(INSTRUCTIONS, Modifier.testTag("symptom-instructions-text"), TextRole.Supporting)
    ActionButton("동의하고 보내기", "symptom-send", style = ButtonStyle.Filled) { check.send() }
    ActionButton("고치기", "symptom-edit", style = ButtonStyle.Outlined) { check.edit() }
}

@Composable
private fun Answered(
    check: SymptomCheck,
    run: Run,
    chatGpt: ChatGpt,
    growth: GrowthRepository,
    photos: GrowthPhotos,
    clock: AppClock,
    today: Today,
    navigator: Navigator,
) {
    Section(QUESTION_LABEL)
    AppText(run.question.text, Modifier.testTag("symptom-asked"))
    Section("답", "${run.question.model.name} · 사진 ${run.question.photos.size}장")
    when (val result = run.result) {
        is Run.Result.Failed -> {
            val problem = result.failure.problem
            ProblemText(result.failure, "symptom-problem")
            if (problem == Problem.USAGE_LIMIT) UsageButton(ButtonStyle.Filled)
            if (problem == Problem.REVOKED || problem == Problem.NO_PLAN_PERMISSION) {
                ActionButton("ChatGPT 연결 열기", "symptom-connect", style = ButtonStyle.Filled) { navigator.open(Screen.ChatGpt) }
            }
            ActionButton("보낼 내용 다시 확인하기", "symptom-again", style = ButtonStyle.Outlined) { check.again() }
        }
        is Run.Result.Answered -> {
            AppText(REFERENCE_ONLY, Modifier.testTag("symptom-reference"), TextRole.Supporting)
            AnswerText(result.reply.text)
            SaveButton(check, run, growth, photos, clock, today)
        }
    }
    Section("결과 나누기")
    CopyReportButton(chatGpt, run)
    ActionButton("질문이나 사진 고쳐 다시 묻기", "symptom-edit") { check.edit() }
}

/** Not [AppText]: that one draws invisible characters between Korean letters, and they would come along when the user copies a part. */
@Composable
private fun AnswerText(text: String) = SelectionContainer {
    BasicText(text, Modifier.testTag("symptom-answer"), style = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface))
}

@Composable
private fun SaveButton(check: SymptomCheck, run: Run, growth: GrowthRepository, photos: GrowthPhotos, clock: AppClock, today: Today) {
    val scope = rememberCoroutineScope()
    var saving by remember(run) { mutableStateOf(false) }
    var failed by remember(run) { mutableStateOf(false) }
    if (run == check.saved) {
        AppText("성장 기록에 저장했어요.", Modifier.testTag("symptom-saved"), TextRole.Supporting)
        return
    }
    ActionButton("기록에 저장", "symptom-save", enabled = !saving, style = ButtonStyle.Outlined) {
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

// ponytail: a second text field, because the shared one has no example text yet. Use design.LabeledField(placeholder = ...) once #43 is in.
@Composable
private fun QuestionField(value: String, error: String?, onValueChange: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    val style = MaterialTheme.typography.bodyLarge
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val (borderWidth, borderColor) = when {
        error != null -> Dimens.emphasis to colors.error
        focused -> Dimens.emphasis to colors.primary
        else -> Dimens.hairline to colors.outline
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        BasicText(QUESTION_LABEL, style = MaterialTheme.typography.labelLarge.copy(color = colors.onSurface))
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth()
                .semantics {
                    contentDescription = QUESTION_LABEL
                    if (error != null) error(error)
                }
                .testTag("symptom-question"),
            textStyle = style.copy(color = colors.onSurface),
            minLines = 3,
            interactionSource = interaction,
            cursorBrush = SolidColor(colors.primary),
            decorationBox = { input ->
                Box(
                    Modifier.fillMaxWidth().background(colors.surface, shape).border(borderWidth, borderColor, shape).padding(Spacing.md),
                ) {
                    if (value.isEmpty()) BasicText(QUESTION_EXAMPLE, style = style.copy(color = colors.onSurfaceVariant))
                    input()
                }
            },
        )
        error?.let { AppText(it, Modifier.testTag("symptom-question-error"), TextRole.Error) }
    }
}

@Composable
private fun SentPhoto(photo: Photo, description: String, tag: String) {
    val bitmap = remember(photo.jpeg) { photo.jpeg.decodeToImageBitmap() }
    Image(bitmap, description, Modifier.size(Dimens.photo).clip(MaterialTheme.shapes.large).testTag(tag), contentScale = ContentScale.Crop)
}
