package com.xdl.upward.ui.project

import android.app.Application
import android.app.AlarmManager
import android.net.Uri
import android.webkit.MimeTypeMap
import com.xdl.upward.data.remote.ImageServerClient
import com.xdl.upward.data.remote.ImageServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.xdl.upward.data.local.AppDatabase
import com.xdl.upward.data.local.ProjectEntity
import com.xdl.upward.data.repository.ConfigRepository
import com.xdl.upward.data.repository.ChallengeRepository
import com.xdl.upward.data.repository.MessageRepository
import com.xdl.upward.data.repository.ProjectRepository
import com.xdl.upward.domain.DailyStatusRecorder
import com.xdl.upward.reminder.RequiredMessageDeadlineHandler
import com.xdl.upward.reminder.GlobalReminderScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.OffsetDateTime

data class ProjectYesterdayCheckStatus(
    val projectName: String,
    val checkInMode: String,
    val hasMorningMessage: Boolean?,
    val hasAfternoonMessage: Boolean?,
    val hasEveningMessage: Boolean?,
    val isViolation: Boolean,
    val isChallenge: Boolean = false
)

data class GlobalReminderStatus(
    val period: String,
    val label: String,
    val time: String,
    val switchOn: Boolean,
    val enabled: Boolean
)

class ProjectListViewModel(application: Application) : AndroidViewModel(application) {
    private val database = AppDatabase.getInstance(application)
    private val repository = ProjectRepository(
        database.projectDao()
    )
    private val messageRepository = MessageRepository(
        database.messageDao()
    )
    private val configRepository = ConfigRepository(
        database.configDao()
    )
    private val challengeRepository = ChallengeRepository(
        database.challengeDao(),
        database.challengeCheckInDao()
    )

    val projects: Flow<List<ProjectEntity>> = repository.observeProjects()

    // 图片上传状态：选图后立刻弹出进度对话框，逐张更新，传完变成结果汇总，用户点“知道了”后清空
    data class UploadUiState(
        val total: Int = 0,
        val done: Int = 0,
        val success: Int = 0,
        val currentName: String = "",
        val lines: List<String> = emptyList(),
        val finished: Boolean = false,
        val message: String = ""
    )

    private val _upload = MutableStateFlow<UploadUiState?>(null)
    val upload: StateFlow<UploadUiState?> = _upload.asStateFlow()
    private var uploadJob: kotlinx.coroutines.Job? = null

    val uploading: Boolean get() = _upload.value?.finished == false

    fun dismissUpload() {
        // 上传中点关闭等于取消剩余图片；已传完的不受影响
        uploadJob?.cancel()
        _upload.value = null
    }

    // 批量上传：每张图一个 POST、原始字节直传，文件名 photo-<时间戳>-<序号>.<扩展名>，逐张记录结果。
    fun uploadImages(uris: List<Uri>) {
        if (uris.isEmpty() || uploading) return
        uploadJob = viewModelScope.launch {
            val config = ImageServerConfig.load(configRepository)
            if (!config.isConfigured) {
                _upload.value = UploadUiState(finished = true, message = "请先在 设置 → 图片服务器 里配置服务器地址、数据源和令牌。")
                return@launch
            }
            val client = ImageServerClient(config)
            val context = getApplication<Application>()
            val stamp = System.currentTimeMillis()
            var state = UploadUiState(total = uris.size, currentName = "准备上传…")
            _upload.value = state
            uris.forEachIndexed { index, uri ->
                val ext = MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(context.contentResolver.getType(uri))
                    ?.takeIf { it.isNotBlank() } ?: "jpg"
                val name = "photo-$stamp-${index + 1}.$ext"
                state = state.copy(currentName = name)
                _upload.value = state
                val line = try {
                    val bytes = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    } ?: throw IllegalStateException("图片读取失败")
                    client.upload(name, bytes)
                    state = state.copy(success = state.success + 1)
                    "✓ $name"
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "✗ $name：${e.message ?: "上传失败"}"
                }
                state = state.copy(done = state.done + 1, lines = state.lines + line)
                _upload.value = state
            }
            val failed = state.total - state.success
            _upload.value = state.copy(
                finished = true,
                currentName = "",
                message = if (failed == 0) "全部上传成功（${state.success} 张）" else "成功 ${state.success} 张，失败 $failed 张"
            )
        }
    }

    private val _violationCount = MutableStateFlow(0)
    val violationCount: StateFlow<Int> = _violationCount.asStateFlow()

    private val _selectedDate = MutableStateFlow(challengeRepository.currentCheckInDate())
    val selectedDate: StateFlow<LocalDate> = _selectedDate.asStateFlow()

    private val _dayStatuses = MutableStateFlow<List<ProjectYesterdayCheckStatus>>(emptyList())
    val dayStatuses: StateFlow<List<ProjectYesterdayCheckStatus>> = _dayStatuses.asStateFlow()

    private val _globalReminderStatuses = MutableStateFlow(
        listOf(
            GlobalReminderStatus("morning", "上午", "07:00", true, false),
            GlobalReminderStatus("afternoon", "下午", "13:00", true, false),
            GlobalReminderStatus("evening", "晚上", "19:30", true, false)
        )
    )
    val globalReminderStatuses: StateFlow<List<GlobalReminderStatus>> = _globalReminderStatuses.asStateFlow()

    init {
        viewModelScope.launch {
            AppDatabase.getInstance(application).violationRecordDao().observeActiveCount().collect { value ->
                _violationCount.value = value
            }
        }
        checkViolationOnEnter()
        refreshGlobalReminderStatuses()
    }

    fun refreshGlobalReminderStatuses() {
        viewModelScope.launch {
            val alarmManager = getApplication<Application>().getSystemService(AlarmManager::class.java)
            val canSchedule = alarmManager.canScheduleExactAlarms()
            val periods = listOf(
                "morning" to "上午",
                "afternoon" to "下午",
                "evening" to "晚上"
            )
            _globalReminderStatuses.value = periods.map { (period, label) ->
                val time = configRepository.getValue("global_reminder_${period}_time")
                    ?: GlobalReminderScheduler.defaultTime(period)
                val switchOn = configRepository.getValue("global_reminder_${period}_enabled") != "0"
                GlobalReminderStatus(
                    period = period,
                    label = label,
                    time = time,
                    switchOn = switchOn,
                    enabled = switchOn && canSchedule && GlobalReminderScheduler.hasActiveAlarm(getApplication(), period)
                )
            }
        }
    }

    fun checkViolationOnEnter() {
        viewModelScope.launch {
            checkRequiredMessageDeadlines()
            // 先落库并生成违规记录，再做挑战判定
            DailyStatusRecorder.sync(getApplication())
            checkViolation()
            selectToday()
        }
    }

    private suspend fun checkRequiredMessageDeadlines() {
        val projects = repository.getProjects()
        for (project in projects) {
            if (project.nextRequiredMessageEndAt.isNotBlank()) {
                RequiredMessageDeadlineHandler.checkAndRecord(getApplication(), project.id)
            }
        }
    }

    /** 加载并持久化指定打卡日的达标情况；结果通过 [dayStatuses] 发布。 */
    fun loadDayStatuses(date: LocalDate) {
        _selectedDate.value = date
        viewModelScope.launch {
            val items = DailyStatusRecorder.computeAndPersist(getApplication(), date)
            if (_selectedDate.value == date) _dayStatuses.value = items
        }
    }

    fun todayCheckInDate(): LocalDate = challengeRepository.currentCheckInDate()

    fun selectToday() = loadDayStatuses(challengeRepository.currentCheckInDate())

    fun shiftSelectedDate(days: Long) {
        val today = challengeRepository.currentCheckInDate()
        val target = _selectedDate.value.plusDays(days)
        loadDayStatuses(if (target.isAfter(today)) today else target)
    }

    private suspend fun checkViolation() {
        val today = challengeRepository.currentCheckInDate()
        val todayText = today.toString()
        val ruleVersion = "challenge_priority_check_in_v4"
        if (
            configRepository.getValue("violation_checked_date") == todayText &&
            configRepository.getValue("violation_rule_version") == ruleVersion
        ) {
            return
        }

        // 违规记录不在这里产生：一次缺卡/失败记一次（含挑战缺卡），由 DailyStatusRecorder.sync 从 daily_status 的失败记录生成。
        // 这里只负责挑战：昨天处于挑战模式且缺卡时，把 active 挑战判为失败。
        val yesterday = today.minusDays(1)
        // 追踪起点之前已经结束的日子不管
        val trackingStart = DailyStatusRecorder.trackingStartAt(configRepository)
        val yesterdayEnd = today.atTime(4, 0).atOffset(trackingStart.offset)
        if (!yesterdayEnd.isAfter(trackingStart)) {
            configRepository.setValue("violation_checked_date", todayText)
            configRepository.setValue("violation_rule_version", ruleVersion)
            return
        }
        for (project in repository.getProjects()) {
            val challenge = challengeRepository.challengeOfDate(project.id, yesterday) ?: continue
            val done = challengeRepository.getCheckIns(challenge.id).any { it.date == yesterday.toString() }
            if (!done && challenge.status == ChallengeRepository.STATUS_ACTIVE) {
                challengeRepository.markAsFailed(challenge.id)
            }
        }
        configRepository.setValue("violation_checked_date", todayText)
        configRepository.setValue("violation_rule_version", ruleVersion)
    }
}
