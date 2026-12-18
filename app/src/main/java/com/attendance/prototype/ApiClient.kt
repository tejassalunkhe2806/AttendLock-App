package com.attendance.prototype

import android.content.Context
import androidx.work.*
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.*

data class HealthResponse(val status: String = "", val serverTimeMs: Long = 0L)
data class ChallengeResponse(val challengeBase64: String, val challengeToken: String, val expiresAtMs: Long)
data class DeviceStatusResponse(
    val bound: Boolean = false,
    val studentId: String? = null,
    val displayName: String? = null,
    val attestationVerified: Boolean = false,
    val status: String? = null
)
data class AdminCodesRequest(val rollNos: List<String>, val rollNumbers: List<String> = rollNos)
data class GeneratedCodeItem(val rollNo: String = "", val code: String = "", val expiresAt: Long = 0L)
data class AdminCodesResponse(val codes: List<GeneratedCodeItem> = emptyList(), val error: String? = null)
data class RebindResponse(val ok: Boolean = false, val rollNo: String = "", val newCode: String = "", val code: String = "", val resetCount: Int = 0, val expiresAtMs: Long = 0L, val error: String? = null)
data class TeacherLoginRequest(val pin: String, val facultyId: String = "FAC01")
data class TeacherLoginResponse(val token: String, val expiresAtMs: Long)
data class DeviceRegisterRequest(
    val studentId: String,
    val publicKeyBase64: String,
    val enrollmentCode: String,
    val androidId: String,
    val deviceModel: String = android.os.Build.MODEL ?: "Android",
    val challengeToken: String = "",
    val attestationChain: List<String> = emptyList()
)
data class RegisterResponse(
    val status: String?,
    val studentId: String?,
    val displayName: String? = null,
    val attestationVerified: Boolean = false,
    val error: String?
)
data class StartSessionRequest(val courseCode: String, val facultyId: String, val roomLat: Double, val roomLng: Double)
data class SessionResponse(
    val sessionId: String,
    val courseCode: String,
    val sessionSecret: String,
    val startedAtMs: Long = 0L,
    val scanWindowUntilMs: Long = 0L
)
data class SyncBatchRequest(val scans: List<ScanEntity>)
data class SyncItemResult(val localId: Long, val status: String, val reason: String)
data class SyncBatchResponse(val results: List<SyncItemResult>)
data class RosterRecord(
    val studentId: String,
    val displayName: String = "",
    val status: String,
    val flags: List<String> = emptyList(),
    val bleVerified: Boolean = false,
    val scanTimestampMs: Long? = null
)
data class RosterResponse(val sessionId: String, val count: Int, val records: List<RosterRecord>)

data class CourseItem(
    val courseCode: String,
    val courseName: String,
    val enrolledCount: Int = 0,
    val rollNos: List<String> = emptyList()
)
data class CoursesResponse(val courses: List<CourseItem> = emptyList())
data class CreateCourseRequest(val courseCode: String, val courseName: String, val rollNos: String)

data class ScheduledClassItem(
    val scheduleId: String,
    val courseCode: String,
    val topic: String? = null,
    val classDate: String,
    val startTime: String,
    val durationMinutes: Int = 60,
    val status: String,
    val sessionId: String? = null,
    val attendanceCount: Int = 0
)
data class ScheduleResponse(
    val today: List<ScheduledClassItem> = emptyList(),
    val upcoming: List<ScheduledClassItem> = emptyList(),
    val completed: List<ScheduledClassItem> = emptyList(),
    val notHeld: List<ScheduledClassItem> = emptyList(),
    val serverTimeMs: Long = 0L
)
data class CreateScheduleRequest(
    val courseCode: String,
    val topic: String,
    val classDate: String,
    val startTime: String,
    val durationMinutes: Int = 60,
    val repeatWeekly: Boolean = false,
    val daysOfWeek: List<Int> = emptyList()
)
data class UpdateScheduleRequest(
    val classDate: String? = null,
    val startTime: String? = null,
    val topic: String? = null,
    val durationMinutes: Int? = null
)

data class ActiveSessionDto(
    val sessionId: String,
    val courseCode: String,
    val sessionSecret: String,
    val startedAtMs: Long = 0L,
    val durationMinutes: Int = 60,
    val scanWindowUntilMs: Long = 0L
)
data class ActiveSessionResponse(val activeSession: ActiveSessionDto? = null)
data class WindowControlRequest(val extendMinutes: Int = 5)
data class WindowControlResponse(val ok: Boolean = false, val sessionId: String = "", val scanWindowUntilMs: Long = 0L)

data class ManualMarkRequest(
    val sessionId: String,
    val rollNo: String,
    val reason: String = "TEACHER_OVERRIDE"
)
data class ScanDecisionRequest(
    val sessionId: String,
    val rollNo: String,
    val reason: String = ""
)

data class DirectoryStudentInput(val rollNo: String, val name: String)
data class UpsertDirectoryStudentsRequest(
    val students: List<DirectoryStudentInput>,
    val courseCodes: List<String> = emptyList()
)

data class StudentOverviewItem(
    val rollNo: String,
    val displayName: String = "",
    val state: String,
    val androidId: String = "",
    val deviceModel: String = "",
    val boundAtMs: Long = 0L,
    val pendingCode: String? = null,
    val expiresAtMs: Long = 0L,
    val attestationVerified: Boolean = false,
    val resetCount: Int = 0,
    val courses: List<String> = emptyList()
)
data class StudentsOverviewResponse(
    val students: List<StudentOverviewItem> = emptyList(),
    val serverTimeMs: Long = 0L
)

data class StudentAnalyticsItem(
    val rollNo: String,
    val displayName: String = "",
    val attended: Int = 0,
    val total: Int = 0,
    val percentage: Double = 0.0,
    val shortage: Boolean = false,
    val pendingReview: Boolean = false
)
data class CourseAnalyticsResponse(
    val courseCode: String = "",
    val totalClasses: Int? = null,
    val totalSessions: Int? = null,
    val classAverage: Double? = null,
    val averagePercentage: Double? = null,
    val below75Count: Int = 0,
    val students: List<StudentAnalyticsItem>? = null,
    val records: List<StudentAnalyticsItem>? = null
)
data class StudentHistoryEntry(
    val sessionId: String,
    val startedAtMs: Long,
    val status: String,
    val reason: String = "",
    val scanTimestampMs: Long? = null,
    val topic: String? = null,
    val durationMinutes: Int? = null
)
data class StudentHistoryResponse(
    val courseCode: String = "",
    val rollNo: String = "",
    val history: List<StudentHistoryEntry> = emptyList()
)

data class StudentCourseAttendanceItem(
    val courseCode: String = "",
    val courseName: String = "",
    val attended: Int = 0,
    val total: Int = 0,
    val percentage: Double = 0.0,
    val shortage: Boolean = false,
    val history: List<StudentHistoryEntry> = emptyList()
)
data class StudentAttendanceResponse(
    val rollNo: String = "",
    val displayName: String = "",
    val bound: Boolean = false,
    val attestationVerified: Boolean = false,
    val overallPercentage: Double = 0.0,
    val courses: List<StudentCourseAttendanceItem> = emptyList()
)

// Offline teacher sync payloads
data class OfflineCourseDto(
    val courseCode: String,
    val courseName: String,
    val facultyId: String = "FAC01"
)
data class OfflineEnrollmentDto(
    val courseCode: String,
    val rollNo: String
)
data class OfflineScheduleDto(
    val scheduleId: String = "",
    val courseCode: String,
    val dayOfWeek: Int,
    val startTime: String,
    val endTime: String,
    val room: String = "",
    val facultyId: String = "FAC01",
    val classDate: String = "",
    val topic: String = "",
    val durationMinutes: Int = 60
)
data class OfflineSessionDto(
    val sessionId: String,
    val courseCode: String,
    val secretHex: String,
    val mode: String = "offline",
    val createdAtMs: Long,
    val active: Boolean,
    val facultyId: String = "FAC01",
    val roomLat: Double = 0.0,
    val roomLng: Double = 0.0,
    val topic: String = "",
    val durationMinutes: Int = 60,
    val endedAtMs: Long? = null,
    val startedOffline: Boolean = true
)
data class OfflineManualMarkDto(
    val sessionId: String,
    val rollNo: String,
    val timestampMs: Long,
    val reason: String = "OFFLINE_MANUAL_MARK"
)
data class TeacherOfflineSyncRequest(
    val courses: List<OfflineCourseDto> = emptyList(),
    val schedules: List<OfflineScheduleDto> = emptyList(),
    val enrollments: List<OfflineEnrollmentDto> = emptyList(),
    val sessions: List<OfflineSessionDto> = emptyList(),
    val endedSessionIds: List<String> = emptyList(),
    val manualMarks: List<OfflineManualMarkDto> = emptyList()
)
data class TeacherOfflineSyncResponse(
    val ok: Boolean = false
)

data class AppLatestResponse(
    val versionCode: Int = 0,
    val versionName: String = "",
    val apkUrl: String = "",
    val sha256: String = "",
    val minSupportedVersionCode: Int = 0,
    val releaseNotes: String = ""
)

interface AttendanceApi {
    @GET("/api/device/status")
    suspend fun getDeviceStatus(@Query("androidId") androidId: String): DeviceStatusResponse

    @GET("/api/student/attendance")
    suspend fun getStudentAttendance(@Query("rollNo") rollNo: String): StudentAttendanceResponse

    @POST("/api/admin/codes")
    suspend fun generateAdminCodes(@Body req: AdminCodesRequest): AdminCodesResponse

    @POST("/api/admin/students")
    suspend fun upsertDirectoryStudents(
        @Header("Authorization") authHeader: String,
        @Body req: UpsertDirectoryStudentsRequest
    ): Map<String, Any>

    @POST("/api/admin/rebind/{rollNo}")
    suspend fun rebindStudentDevice(@Path("rollNo") rollNo: String): RebindResponse

    @GET("/api/admin/students-overview")
    suspend fun getStudentsOverview(): StudentsOverviewResponse

    @GET("/health")
    suspend fun getHealth(): HealthResponse

    @GET("/api/app/latest")
    suspend fun getLatestApp(): AppLatestResponse

    @GET("/api/device/challenge")
    suspend fun getDeviceChallenge(): ChallengeResponse

    @POST("/api/teacher/login")
    suspend fun loginTeacher(@Body body: TeacherLoginRequest): TeacherLoginResponse

    @POST("/api/teacher/sync-offline")
    suspend fun syncTeacherOffline(
        @Header("Authorization") authHeader: String,
        @Body body: TeacherOfflineSyncRequest
    ): TeacherOfflineSyncResponse

    @POST("/api/device/register")
    suspend fun registerDevice(@Body body: DeviceRegisterRequest): RegisterResponse

    @POST("/api/session/start")
    suspend fun startSession(
        @Header("Authorization") authHeader: String,
        @Body body: StartSessionRequest
    ): SessionResponse

    @POST("/api/session/{sessionId}/window")
    suspend fun updateScanWindow(
        @Header("Authorization") authHeader: String,
        @Path("sessionId") sessionId: String,
        @Body body: WindowControlRequest
    ): WindowControlResponse

    @POST("/api/attendance/sync")
    suspend fun syncScans(@Body body: SyncBatchRequest): SyncBatchResponse

    @GET("/api/session/{sessionId}/roster")
    suspend fun getRoster(
        @Header("Authorization") authHeader: String,
        @Path("sessionId") sessionId: String
    ): RosterResponse

    @GET("/api/courses")
    suspend fun getCourses(@Header("Authorization") authHeader: String): CoursesResponse

    @POST("/api/courses")
    suspend fun saveCourse(
        @Header("Authorization") authHeader: String,
        @Body body: CreateCourseRequest
    ): Map<String, Any>

    @GET("/api/schedule")
    suspend fun getSchedule(@Header("Authorization") authHeader: String): ScheduleResponse

    @POST("/api/schedule")
    suspend fun createSchedule(
        @Header("Authorization") authHeader: String,
        @Body body: CreateScheduleRequest
    ): Map<String, Any>

    @PATCH("/api/schedule/{scheduleId}")
    suspend fun updateSchedule(
        @Header("Authorization") authHeader: String,
        @Path("scheduleId") scheduleId: String,
        @Body body: UpdateScheduleRequest
    ): Map<String, Any>

    @DELETE("/api/schedule/{scheduleId}")
    suspend fun deleteSchedule(
        @Header("Authorization") authHeader: String,
        @Path("scheduleId") scheduleId: String
    ): Map<String, Any>

    @POST("/api/schedule/{scheduleId}/start")
    suspend fun startScheduledSession(
        @Header("Authorization") authHeader: String,
        @Path("scheduleId") scheduleId: String
    ): SessionResponse

    @GET("/api/sessions/active")
    suspend fun getActiveSession(@Header("Authorization") authHeader: String): ActiveSessionResponse

    @POST("/api/session/{sessionId}/end")
    suspend fun endSession(
        @Header("Authorization") authHeader: String,
        @Path("sessionId") sessionId: String
    ): Map<String, Any>

    @POST("/api/admin/manual-mark")
    suspend fun manualMark(
        @Header("Authorization") authHeader: String,
        @Body body: ManualMarkRequest
    ): Map<String, Any>

    @POST("/api/admin/approve-scan")
    suspend fun approveScan(
        @Header("Authorization") authHeader: String,
        @Body body: ScanDecisionRequest
    ): Map<String, Any>

    @POST("/api/admin/reject-scan")
    suspend fun rejectScan(
        @Header("Authorization") authHeader: String,
        @Body body: ScanDecisionRequest
    ): Map<String, Any>

    @GET("/api/analytics/course/{courseCode}")
    suspend fun getCourseAnalytics(
        @Header("Authorization") authHeader: String,
        @Path("courseCode") courseCode: String
    ): CourseAnalyticsResponse

    @GET("/api/analytics/course/{courseCode}/student/{rollNo}")
    suspend fun getStudentHistory(
        @Header("Authorization") authHeader: String,
        @Path("courseCode") courseCode: String,
        @Path("rollNo") rollNo: String
    ): StudentHistoryResponse
}

object ApiClient {
    fun getBaseUrl(context: Context): String {
        return "https://smartattendance-production-f3d0d029.up.railway.app"
    }

    fun getTeacherToken(context: Context): String {
        return "test-teacher-mode"
    }

    fun parseHttpError(e: retrofit2.HttpException): String {
        val raw = try { e.response()?.errorBody()?.string().orEmpty() } catch (_: Exception) { "" }
        val msg = try {
            org.json.JSONObject(raw).optString("error").ifBlank { "" }
        } catch (_: Exception) { "" }
        return msg.ifBlank { "Server error (HTTP ${e.code()})" }
    }

    fun create(context: Context): AttendanceApi {
        return Retrofit.Builder()
            .baseUrl(getBaseUrl(context) + "/")
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(AttendanceApi::class.java)
    }

    suspend fun flushQueueNow(context: Context) {
        val dao = AppDatabase.get(context).scanDao()
        val pending = dao.getPending()
        if (pending.isEmpty()) return

        val api = create(context)
        val response = api.syncScans(SyncBatchRequest(pending))
        var hasWaitingTeacherSession = false
        for (res in response.results) {
            if (res.status == "SESSION_NOT_SYNCED_YET") {
                dao.updateResult(
                    res.localId,
                    "QUEUED_OFFLINE",
                    "Waiting for teacher to sync class..."
                )
                hasWaitingTeacherSession = true
            } else {
                dao.updateResult(res.localId, res.status, res.reason)
            }
        }
        if (hasWaitingTeacherSession) {
            scheduleBackgroundSync(context)
        }
    }

    fun scheduleBackgroundSync(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "attendance_offline_sync",
            ExistingWorkPolicy.REPLACE,
            request
        )
    }
}

class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        var teacherOk = true
        var studentOk = true
        try {
            teacherOk = TeacherOfflineStore.syncNow(applicationContext)
        } catch (_: Exception) {
            teacherOk = false
        }
        try {
            ApiClient.flushQueueNow(applicationContext)
        } catch (_: Exception) {
            studentOk = false
        }
        return if (studentOk && teacherOk) Result.success() else Result.retry()
    }
}
