package com.attendance.prototype

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class CachedActiveSession(
    val sessionId: String,
    val courseCode: String,
    val sessionSecret: String,
    val startedAtMs: Long,
    val scanWindowUntilMs: Long
)

object TeacherOfflineStore {
    private const val PREFS_NAME = "attendlock_teacher_offline"
    private val gson = Gson()
    private val syncMutex = Mutex()
    private val queueLock = Any()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveSchedule(context: Context, schedule: ScheduleResponse) {
        prefs(context).edit().putString("cached_schedule", gson.toJson(schedule)).apply()
    }

    fun getSchedule(context: Context): ScheduleResponse {
        val raw = prefs(context).getString("cached_schedule", null) ?: return ScheduleResponse()
        return try {
            gson.fromJson(raw, ScheduleResponse::class.java) ?: ScheduleResponse()
        } catch (_: Exception) {
            ScheduleResponse()
        }
    }

    fun saveCourses(context: Context, courses: List<CourseItem>) {
        prefs(context).edit().putString("cached_courses", gson.toJson(courses)).apply()
    }

    fun getCourses(context: Context): List<CourseItem> {
        val raw = prefs(context).getString("cached_courses", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<CourseItem>>() {}.type
            gson.fromJson<List<CourseItem>>(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveStudentsOverview(context: Context, students: List<StudentOverviewItem>) {
        prefs(context).edit().putString("cached_students", gson.toJson(students)).apply()
    }

    fun getStudentsOverview(context: Context): List<StudentOverviewItem> {
        val raw = prefs(context).getString("cached_students", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<StudentOverviewItem>>() {}.type
            gson.fromJson<List<StudentOverviewItem>>(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveStudentKeys(context: Context, keys: List<StudentKeyItem>) {
        prefs(context).edit().putString("cached_student_keys", gson.toJson(keys)).apply()
    }

    fun getStudentKeyMap(context: Context): Map<String, StudentKeyItem> {
        val raw = prefs(context).getString("cached_student_keys", null) ?: return emptyMap()
        return try {
            val type = object : TypeToken<List<StudentKeyItem>>() {}.type
            val list = gson.fromJson<List<StudentKeyItem>>(raw, type) ?: emptyList()
            list.filter { it.rollNo.isNotBlank() && it.publicKeyBase64.isNotBlank() }
                .associateBy { it.rollNo.trim().uppercase() }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun saveLatestApkUrl(context: Context, url: String) {
        if (url.isNotBlank()) {
            prefs(context).edit().putString("cached_apk_url", url.trim()).apply()
        }
    }

    fun getLatestApkUrl(context: Context): String {
        return prefs(context).getString("cached_apk_url", "")?.trim().orEmpty()
    }

    fun saveCourseAnalytics(context: Context, courseCode: String, analytics: CourseAnalyticsResponse) {
        prefs(context).edit()
            .putString("cached_analytics_${courseCode.uppercase()}", gson.toJson(analytics))
            .apply()
    }

    fun getCourseAnalytics(context: Context, courseCode: String): CourseAnalyticsResponse? {
        val raw = prefs(context).getString("cached_analytics_${courseCode.uppercase()}", null)
            ?: return null
        return try {
            gson.fromJson(raw, CourseAnalyticsResponse::class.java)
        } catch (_: Exception) {
            null
        }
    }

    fun saveActiveSession(context: Context, session: CachedActiveSession?) {
        val editor = prefs(context).edit()
        if (session == null) {
            editor.remove("active_session")
        } else {
            editor.putString("active_session", gson.toJson(session))
        }
        editor.apply()
    }

    fun getActiveSession(context: Context): CachedActiveSession? {
        val raw = prefs(context).getString("active_session", null) ?: return null
        return try {
            gson.fromJson(raw, CachedActiveSession::class.java)
        } catch (_: Exception) {
            null
        }
    }

    fun saveRoster(context: Context, sessionId: String, records: List<RosterRecord>) {
        prefs(context).edit().putString("roster_$sessionId", gson.toJson(records)).apply()
    }

    fun getRoster(context: Context, sessionId: String): List<RosterRecord> {
        val raw = prefs(context).getString("roster_$sessionId", null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<RosterRecord>>() {}.type
            gson.fromJson<List<RosterRecord>>(raw, type) ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getLastSyncTimestampMs(context: Context): Long =
        prefs(context).getLong("last_sync_ms", 0L)

    fun markSyncedNow(context: Context) {
        prefs(context).edit().putLong("last_sync_ms", System.currentTimeMillis()).apply()
    }

    private inline fun <reified T> readQueue(context: Context, key: String): MutableList<T> {
        val raw = prefs(context).getString(key, null) ?: return mutableListOf()
        return try {
            val type = object : TypeToken<MutableList<T>>() {}.type
            gson.fromJson<MutableList<T>>(raw, type) ?: mutableListOf()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun readEndedQueue(context: Context): MutableList<OfflineEndedSessionDto> {
        val raw = prefs(context).getString("q_ended", null) ?: return mutableListOf()
        val out = mutableListOf<OfflineEndedSessionDto>()
        try {
            val arr = JsonParser.parseString(raw).asJsonArray
            for (el in arr) {
                if (el.isJsonPrimitive) {
                    val sid = el.asString.trim()
                    if (sid.isNotEmpty()) out.add(OfflineEndedSessionDto(sid, System.currentTimeMillis()))
                } else if (el.isJsonObject) {
                    val obj = el.asJsonObject
                    val sid = obj.get("sessionId")?.asString?.trim().orEmpty()
                    val ts = obj.get("endedAtMs")?.asLong ?: System.currentTimeMillis()
                    if (sid.isNotEmpty()) out.add(OfflineEndedSessionDto(sid, ts))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun <T> writeQueue(context: Context, key: String, items: List<T>) {
        prefs(context).edit().putString(key, gson.toJson(items)).apply()
    }

    fun pendingSyncCount(context: Context): Int = synchronized(queueLock) {
        readQueue<OfflineCourseDto>(context, "q_courses").size +
            readQueue<OfflineScheduleDto>(context, "q_schedules").size +
            readQueue<OfflineEnrollmentDto>(context, "q_enrollments").size +
            readQueue<OfflineSessionDto>(context, "q_sessions").size +
            readEndedQueue(context).size +
            readQueue<OfflineScanDto>(context, "q_scans").size +
            readQueue<OfflineManualMarkDto>(context, "q_marks").size
    }

    fun isSessionQueuedOffline(context: Context, sessionId: String): Boolean = synchronized(queueLock) {
        readQueue<OfflineSessionDto>(context, "q_sessions").any { it.sessionId == sessionId }
    }

    fun queuedManualMarkRolls(context: Context, sessionId: String): Set<String> = synchronized(queueLock) {
        readQueue<OfflineManualMarkDto>(context, "q_marks")
            .filter { it.sessionId == sessionId }
            .map { it.rollNo.trim().uppercase() }
            .toSet()
    }

    fun queuedOfflineScanRolls(context: Context, sessionId: String): Set<String> = synchronized(queueLock) {
        readQueue<OfflineScanDto>(context, "q_scans")
            .filter { it.sessionId == sessionId }
            .map { it.rollNo.trim().uppercase() }
            .toSet()
    }

    fun recordOfflineCourse(context: Context, courseCode: String, courseName: String, rollNosRaw: String) {
        val code = courseCode.trim().uppercase()
        val name = courseName.trim().ifEmpty { code }
        val rolls = rollNosRaw.split(",", "\n", " ", "\t")
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()

        val currentCourses = getCourses(context).toMutableList()
        val idx = currentCourses.indexOfFirst { it.courseCode.equals(code, ignoreCase = true) }
        if (idx >= 0) {
            val merged = (currentCourses[idx].rollNos + rolls).distinct()
            currentCourses[idx] = currentCourses[idx].copy(
                courseName = name,
                enrolledCount = merged.size,
                rollNos = merged
            )
        } else {
            currentCourses.add(CourseItem(code, name, rolls.size, rolls))
        }
        saveCourses(context, currentCourses)

        synchronized(queueLock) {
            val qCourses = readQueue<OfflineCourseDto>(context, "q_courses")
            qCourses.removeAll { it.courseCode.equals(code, ignoreCase = true) }
            qCourses.add(OfflineCourseDto(code, name))
            writeQueue(context, "q_courses", qCourses)

            if (rolls.isNotEmpty()) {
                val qEnroll = readQueue<OfflineEnrollmentDto>(context, "q_enrollments")
                for (r in rolls) {
                    if (qEnroll.none { it.courseCode == code && it.rollNo == r }) {
                        qEnroll.add(OfflineEnrollmentDto(code, r))
                    }
                }
                writeQueue(context, "q_enrollments", qEnroll)
            }
        }
        ApiClient.scheduleBackgroundSync(context)
    }

    fun recordOfflineSchedule(context: Context, req: CreateScheduleRequest) {
        val code = req.courseCode.trim().uppercase()
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val nowMs = System.currentTimeMillis()
        val localSchedId = "offline_sched_${nowMs}"
        val localItem = ScheduledClassItem(
            scheduleId = localSchedId,
            courseCode = code,
            topic = req.topic.ifBlank { null },
            classDate = req.classDate,
            startTime = req.startTime,
            durationMinutes = req.durationMinutes,
            status = "SCHEDULED"
        )
        val cur = getSchedule(context)
        val updated = if (req.classDate == todayStr) {
            cur.copy(today = cur.today + localItem)
        } else {
            cur.copy(upcoming = cur.upcoming + localItem)
        }
        saveSchedule(context, updated)

        val cal = Calendar.getInstance()
        try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(req.classDate)?.let { cal.time = it }
        } catch (_: Exception) {}
        val daysToSave = if (req.daysOfWeek.isNotEmpty()) {
            req.daysOfWeek.distinct()
        } else {
            listOf(((cal.get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1)
        }
        val endTimeStr = try {
            val tFmt = SimpleDateFormat("HH:mm", Locale.US)
            val tCal = Calendar.getInstance()
            tFmt.parse(req.startTime)?.let { tCal.time = it }
            tCal.add(Calendar.MINUTE, req.durationMinutes.coerceAtLeast(1))
            tFmt.format(tCal.time)
        } catch (_: Exception) { req.startTime }

        synchronized(queueLock) {
            val qSched = readQueue<OfflineScheduleDto>(context, "q_schedules")
            daysToSave.forEachIndexed { idx, dow ->
                val sid = if (idx == 0) localSchedId else "${localSchedId}_d$idx"
                qSched.add(
                    OfflineScheduleDto(
                        scheduleId = sid,
                        courseCode = code,
                        dayOfWeek = dow,
                        startTime = req.startTime,
                        endTime = endTimeStr,
                        classDate = req.classDate,
                        topic = req.topic.trim(),
                        durationMinutes = req.durationMinutes
                    )
                )
            }
            writeQueue(context, "q_schedules", qSched)
        }
        ApiClient.scheduleBackgroundSync(context)
    }

    fun recordOfflineSessionStart(
        context: Context,
        sessionId: String,
        courseCode: String,
        secretHex: String,
        startedAtMs: Long,
        scanWindowUntilMs: Long,
        lat: Double = 0.0,
        lng: Double = 0.0,
        scheduleId: String? = null
    ) {
        val code = courseCode.trim().uppercase()
        saveActiveSession(
            context,
            CachedActiveSession(sessionId, code, secretHex, startedAtMs, scanWindowUntilMs)
        )
        saveRoster(context, sessionId, emptyList())

        val courses = getCourses(context).toMutableList()
        if (courses.none { it.courseCode.equals(code, ignoreCase = true) }) {
            courses.add(CourseItem(code, code, 0, emptyList()))
            saveCourses(context, courses)
        }

        if (!scheduleId.isNullOrBlank()) {
            val cur = getSchedule(context)
            saveSchedule(
                context,
                cur.copy(
                    today = cur.today.map { if (it.scheduleId == scheduleId) it.copy(status = "LIVE", sessionId = sessionId) else it },
                    upcoming = cur.upcoming.map { if (it.scheduleId == scheduleId) it.copy(status = "LIVE", sessionId = sessionId) else it }
                )
            )
        }

        synchronized(queueLock) {
            val qSessions = readQueue<OfflineSessionDto>(context, "q_sessions")
            qSessions.removeAll { it.sessionId == sessionId }
            qSessions.add(
                OfflineSessionDto(
                    sessionId = sessionId,
                    courseCode = code,
                    secretHex = secretHex,
                    mode = "offline",
                    createdAtMs = startedAtMs,
                    active = true,
                    roomLat = lat,
                    roomLng = lng,
                    scheduleId = scheduleId
                )
            )
            writeQueue(context, "q_sessions", qSessions)
        }
        ApiClient.scheduleBackgroundSync(context)
    }

    fun recordOfflineScan(
        context: Context,
        scan: OfflineScanDto,
        displayName: String = "",
        bleVerifiedLocal: Boolean = false,
        keyPending: Boolean = false
    ): List<RosterRecord> {
        val cleanRoll = scan.rollNo.trim().uppercase()
        val roster = getRoster(context, scan.sessionId).toMutableList()
        val flags = buildList {
            add("OFFLINE_LOCAL")
            if (keyPending) add("KEY_PENDING")
        }
        val rec = RosterRecord(
            studentId = cleanRoll,
            displayName = displayName,
            status = if (bleVerifiedLocal) "VERIFIED" else "FLAGGED",
            flags = flags,
            bleVerified = bleVerifiedLocal,
            scanTimestampMs = scan.scanTimestampMs
        )
        val idx = roster.indexOfFirst { it.studentId.equals(cleanRoll, ignoreCase = true) }
        if (idx >= 0) {
            val old = roster[idx]
            if (!old.bleVerified || bleVerifiedLocal) {
                roster[idx] = rec
            }
        } else {
            roster.add(rec)
        }
        saveRoster(context, scan.sessionId, roster)

        synchronized(queueLock) {
            val qScans = readQueue<OfflineScanDto>(context, "q_scans")
            val existingIdx = qScans.indexOfFirst {
                it.sessionId == scan.sessionId && it.rollNo.equals(cleanRoll, ignoreCase = true)
            }
            if (existingIdx >= 0) {
                val prev = qScans[existingIdx]
                if (prev.bleTokenHex.isEmpty() || scan.bleTokenHex.isNotEmpty()) {
                    qScans[existingIdx] = scan
                }
            } else {
                qScans.add(scan)
            }
            writeQueue(context, "q_scans", qScans)
        }
        ApiClient.scheduleBackgroundSync(context)
        return roster
    }

    fun recordOfflineManualMark(
        context: Context,
        sessionId: String,
        rollNo: String,
        displayName: String = "",
        reason: String = "OFFLINE_MANUAL_MARK"
    ): List<RosterRecord> {
        val cleanRoll = rollNo.trim().uppercase()
        val nowMs = System.currentTimeMillis()
        val roster = getRoster(context, sessionId).toMutableList()
        val idx = roster.indexOfFirst { it.studentId.equals(cleanRoll, ignoreCase = true) }
        val rec = RosterRecord(
            studentId = cleanRoll,
            displayName = displayName,
            status = "MANUAL_OVERRIDE",
            bleVerified = false,
            scanTimestampMs = nowMs
        )
        if (idx >= 0) roster[idx] = rec else roster.add(rec)
        saveRoster(context, sessionId, roster)

        synchronized(queueLock) {
            val qMarks = readQueue<OfflineManualMarkDto>(context, "q_marks")
            qMarks.removeAll { it.sessionId == sessionId && it.rollNo == cleanRoll }
            qMarks.add(OfflineManualMarkDto(sessionId, cleanRoll, nowMs, reason))
            writeQueue(context, "q_marks", qMarks)
        }
        ApiClient.scheduleBackgroundSync(context)
        return roster
    }

    fun markSessionEndedIfQueued(context: Context, sessionId: String) {
        val endedAtMs = System.currentTimeMillis()
        synchronized(queueLock) {
            val qSessions = readQueue<OfflineSessionDto>(context, "q_sessions")
            val sIdx = qSessions.indexOfFirst { it.sessionId == sessionId }
            if (sIdx >= 0) {
                qSessions[sIdx] = qSessions[sIdx].copy(active = false, endedAtMs = endedAtMs)
                writeQueue(context, "q_sessions", qSessions)
            }
        }
    }

    fun recordOfflineSessionEnd(context: Context, sessionId: String) {
        val count = getRoster(context, sessionId).count {
            it.status in setOf("VERIFIED", "APPROVED_OVERRIDE", "MANUAL_OVERRIDE")
        }
        saveActiveSession(context, null)

        val cur = getSchedule(context)
        saveSchedule(
            context,
            cur.copy(
                today = cur.today.map { if (it.sessionId == sessionId) it.copy(status = "COMPLETED", attendanceCount = count) else it },
                upcoming = cur.upcoming.map { if (it.sessionId == sessionId) it.copy(status = "COMPLETED", attendanceCount = count) else it }
            )
        )

        val endedAtMs = System.currentTimeMillis()
        synchronized(queueLock) {
            val qSessions = readQueue<OfflineSessionDto>(context, "q_sessions")
            val sIdx = qSessions.indexOfFirst { it.sessionId == sessionId }
            if (sIdx >= 0) {
                qSessions[sIdx] = qSessions[sIdx].copy(active = false, endedAtMs = endedAtMs)
                writeQueue(context, "q_sessions", qSessions)
            }
            val qEnded = readEndedQueue(context)
            if (qEnded.none { it.sessionId == sessionId }) {
                qEnded.add(OfflineEndedSessionDto(sessionId, endedAtMs))
                writeQueue(context, "q_ended", qEnded)
            }
        }
        ApiClient.scheduleBackgroundSync(context)
    }

    suspend fun syncNow(context: Context): Boolean = syncMutex.withLock {
        val courses: List<OfflineCourseDto>
        val schedules: List<OfflineScheduleDto>
        val enrollments: List<OfflineEnrollmentDto>
        val sessions: List<OfflineSessionDto>
        val ended: List<OfflineEndedSessionDto>
        val scans: List<OfflineScanDto>
        val marks: List<OfflineManualMarkDto>

        synchronized(queueLock) {
            courses = readQueue<OfflineCourseDto>(context, "q_courses").toList()
            schedules = readQueue<OfflineScheduleDto>(context, "q_schedules").toList()
            enrollments = readQueue<OfflineEnrollmentDto>(context, "q_enrollments").toList()
            sessions = readQueue<OfflineSessionDto>(context, "q_sessions").toList()
            ended = readEndedQueue(context).toList()
            scans = readQueue<OfflineScanDto>(context, "q_scans").toList()
            marks = readQueue<OfflineManualMarkDto>(context, "q_marks").toList()
        }

        if (courses.isEmpty() && schedules.isEmpty() && enrollments.isEmpty() &&
            sessions.isEmpty() && ended.isEmpty() && scans.isEmpty() && marks.isEmpty()
        ) {
            return@withLock true
        }

        val api = ApiClient.create(context)
        val auth = "Bearer ${ApiClient.getTeacherToken(context)}"
        val res = api.syncTeacherOffline(
            auth,
            TeacherOfflineSyncRequest(
                courses = courses,
                schedules = schedules,
                enrollments = enrollments,
                sessions = sessions,
                endedSessionIds = ended,
                offlineScans = scans,
                manualMarks = marks
            )
        )
        if (!res.ok) return@withLock false

        val settledStatuses = setOf("VERIFIED", "FLAGGED", "OFFLINE_FLAGGED", "ALREADY_MARKED", "REJECTED")
        var scansPendingRetry = false

        synchronized(queueLock) {
            val syncedCourses = courses.toSet()
            val syncedSchedules = schedules.toSet()
            val syncedEnrollments = enrollments.toSet()
            val syncedSessions = sessions.toSet()
            val syncedEndedIds = ended.map { it.sessionId }.toSet()
            val syncedMarks = marks.toSet()

            writeQueue(context, "q_courses", readQueue<OfflineCourseDto>(context, "q_courses").filter { it !in syncedCourses })
            writeQueue(context, "q_schedules", readQueue<OfflineScheduleDto>(context, "q_schedules").filter { it !in syncedSchedules })
            writeQueue(context, "q_enrollments", readQueue<OfflineEnrollmentDto>(context, "q_enrollments").filter { it !in syncedEnrollments })
            writeQueue(context, "q_sessions", readQueue<OfflineSessionDto>(context, "q_sessions").filter { it !in syncedSessions })
            writeQueue(context, "q_ended", readEndedQueue(context).filter { it.sessionId !in syncedEndedIds })
            writeQueue(context, "q_marks", readQueue<OfflineManualMarkDto>(context, "q_marks").filter { it !in syncedMarks })

            if (scans.isNotEmpty()) {
                if (res.scanResults.isEmpty()) {
                    Log.w("TeacherOfflineStore", "Backend returned no scanResults; keeping offlineScans queued until backend is updated")
                    scansPendingRetry = true
                } else {
                    val resultByLocalId = res.scanResults.filter { !it.localId.isNullOrBlank() }.associateBy { it.localId!! }
                    val settledLocalIds = mutableSetOf<String>()
                    for (s in scans) {
                        val r = resultByLocalId[s.localId]
                            ?: res.scanResults.firstOrNull { it.rollNo.equals(s.rollNo, ignoreCase = true) }
                        if (r != null && r.status in settledStatuses) {
                            settledLocalIds.add(s.localId)
                        } else {
                            scansPendingRetry = true
                        }
                    }
                    writeQueue(context, "q_scans", readQueue<OfflineScanDto>(context, "q_scans").filter { it.localId !in settledLocalIds })
                }
            }
        }

        if (res.warnings.isNotEmpty()) {
            Log.w("TeacherOfflineStore", "Sync warnings: ${res.warnings.joinToString("; ")}")
        }
        markSyncedNow(context)
        return@withLock !scansPendingRetry
    }
}