package com.example.data.sync

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

enum class PendingEntityType {
    GALERI,
    ASPIRASI_ADD,
    ASPIRASI_RESPOND,
    KAS_RT,
    PENGURUS,
    UNDANGAN,
    INVENTARIS
}

data class PendingUploadTask(
    val taskKey: String,
    val entityType: PendingEntityType,
    val itemId: String,
    val action: String,
    val payloadJson: String,
    val photoClientIdsJson: String = "{}",
    val retryCount: Int = 0,
    val nextRetryAtMillis: Long = 0L,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val lastAttemptAtMillis: Long = 0L,
    val lastError: String = ""
)

/**
 * Antrean lokal persisten berbasis SharedPreferences untuk menyimpan unggahan foto & data
 * yang tertunda akibat jaringan tidak stabil / offline agar dapat dikirim ulang secara otomatis
 * dengan exponential backoff tanpa duplikasi baris di Spreadsheet.
 */
class PendingUploadQueue(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _pendingTasks = MutableStateFlow<List<PendingUploadTask>>(emptyList())
    val pendingTasks: StateFlow<List<PendingUploadTask>> = _pendingTasks.asStateFlow()

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == KEY_TASKS) {
            reloadFromPrefs()
        }
    }

    init {
        reloadFromPrefs()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    fun reloadFromPrefs() {
        val loaded = synchronized(queueLock) {
            readTasksLocked()
        }
        _pendingTasks.value = loaded
        _pendingCount.value = loaded.size
    }

    fun hasPendingTasks(): Boolean {
        return synchronized(queueLock) {
            readTasksLocked().isNotEmpty()
        }
    }

    fun getTask(taskKey: String): PendingUploadTask? {
        return synchronized(queueLock) {
            readTasksLocked().firstOrNull { it.taskKey == taskKey }
        }
    }

    fun getDueTasks(
        nowMillis: Long = System.currentTimeMillis(),
        includeNotDue: Boolean = false
    ): List<PendingUploadTask> {
        return synchronized(queueLock) {
            val all = readTasksLocked()
            val filtered = if (includeNotDue) {
                all
            } else {
                all.filter { it.nextRetryAtMillis <= nowMillis }
            }
            filtered.sortedBy { it.createdAtMillis }
        }
    }

    fun enqueueOrUpdate(task: PendingUploadTask) {
        val updatedList = synchronized(queueLock) {
            val list = readTasksLocked().toMutableList()
            val existingIdx = list.indexOfFirst { it.taskKey == task.taskKey }
            if (existingIdx != -1) {
                val existing = list[existingIdx]
                val mergedClientIds = mergeClientIdObjects(existing.photoClientIdsJson, task.photoClientIdsJson)
                list[existingIdx] = task.copy(
                    photoClientIdsJson = mergedClientIds,
                    createdAtMillis = minOf(existing.createdAtMillis, task.createdAtMillis)
                )
            } else {
                list.add(task)
            }
            writeTasksLocked(list)
            list
        }
        _pendingTasks.value = updatedList
        _pendingCount.value = updatedList.size
    }

    fun updatePayload(
        taskKey: String,
        newPayloadJson: String,
        photoClientIdsJson: String? = null
    ) {
        val updatedList = synchronized(queueLock) {
            val list = readTasksLocked().toMutableList()
            val idx = list.indexOfFirst { it.taskKey == taskKey }
            if (idx != -1) {
                val cur = list[idx]
                list[idx] = cur.copy(
                    payloadJson = newPayloadJson,
                    photoClientIdsJson = if (!photoClientIdsJson.isNullOrBlank()) {
                        mergeClientIdObjects(cur.photoClientIdsJson, photoClientIdsJson)
                    } else {
                        cur.photoClientIdsJson
                    }
                )
                writeTasksLocked(list)
            }
            list
        }
        _pendingTasks.value = updatedList
        _pendingCount.value = updatedList.size
    }

    fun markRetryFailure(
        taskKey: String,
        errorMessage: String,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val updatedList = synchronized(queueLock) {
            val list = readTasksLocked().toMutableList()
            val idx = list.indexOfFirst { it.taskKey == taskKey }
            if (idx != -1) {
                val cur = list[idx]
                val nextCount = cur.retryCount + 1
                val delayMs = calculateBackoffMs(cur.retryCount)
                list[idx] = cur.copy(
                    retryCount = nextCount,
                    lastAttemptAtMillis = nowMillis,
                    nextRetryAtMillis = nowMillis + delayMs,
                    lastError = errorMessage
                )
                writeTasksLocked(list)
            }
            list
        }
        _pendingTasks.value = updatedList
        _pendingCount.value = updatedList.size
    }

    fun resetBackoffForAll() {
        val updatedList = synchronized(queueLock) {
            val list = readTasksLocked().map { it.copy(nextRetryAtMillis = 0L) }
            writeTasksLocked(list)
            list
        }
        _pendingTasks.value = updatedList
        _pendingCount.value = updatedList.size
    }

    fun remove(taskKey: String) {
        val updatedList = synchronized(queueLock) {
            val list = readTasksLocked().filterNot { it.taskKey == taskKey }
            writeTasksLocked(list)
            list
        }
        _pendingTasks.value = updatedList
        _pendingCount.value = updatedList.size
    }

    fun clearAll() {
        synchronized(queueLock) {
            prefs.edit().remove(KEY_TASKS).commit()
        }
        _pendingTasks.value = emptyList()
        _pendingCount.value = 0
    }

    private fun readTasksLocked(): List<PendingUploadTask> {
        val raw = prefs.getString(KEY_TASKS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<PendingUploadTask>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val taskKey = obj.optString("taskKey", "").trim()
                val typeStr = obj.optString("entityType", "")
                val entityType = PendingEntityType.entries.firstOrNull { it.name == typeStr } ?: continue
                val itemId = obj.optString("itemId", "").trim()
                if (taskKey.isBlank() || itemId.isBlank()) continue
                result.add(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = entityType,
                        itemId = itemId,
                        action = obj.optString("action", "add"),
                        payloadJson = obj.optString("payloadJson", "{}"),
                        photoClientIdsJson = obj.optString("photoClientIdsJson", "{}"),
                        retryCount = obj.optInt("retryCount", 0),
                        nextRetryAtMillis = obj.optLong("nextRetryAtMillis", 0L),
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                        lastAttemptAtMillis = obj.optLong("lastAttemptAtMillis", 0L),
                        lastError = obj.optString("lastError", "")
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeTasksLocked(tasks: List<PendingUploadTask>) {
        val arr = JSONArray()
        tasks.forEach { task ->
            arr.put(
                JSONObject().apply {
                    put("taskKey", task.taskKey)
                    put("entityType", task.entityType.name)
                    put("itemId", task.itemId)
                    put("action", task.action)
                    put("payloadJson", task.payloadJson)
                    put("photoClientIdsJson", task.photoClientIdsJson)
                    put("retryCount", task.retryCount)
                    put("nextRetryAtMillis", task.nextRetryAtMillis)
                    put("createdAtMillis", task.createdAtMillis)
                    put("lastAttemptAtMillis", task.lastAttemptAtMillis)
                    put("lastError", task.lastError)
                }
            )
        }
        prefs.edit().putString(KEY_TASKS, arr.toString()).commit()
    }

    private fun mergeClientIdObjects(existingRaw: String, newRaw: String): String {
        val base = try {
            if (existingRaw.isBlank()) JSONObject() else JSONObject(existingRaw)
        } catch (_: Exception) {
            JSONObject()
        }
        val incoming = try {
            if (newRaw.isBlank()) JSONObject() else JSONObject(newRaw)
        } catch (_: Exception) {
            JSONObject()
        }
        val keys = incoming.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = incoming.optString(k, "").trim()
            if (v.isNotBlank()) {
                base.put(k, v)
            }
        }
        return base.toString()
    }

    companion object {
        const val PREFS_NAME = "aplikasi_warga_upload_queue"
        private const val KEY_TASKS = "pending_upload_tasks_v1"
        private const val BASE_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 300_000L
        private val queueLock = Any()

        fun buildTaskKey(entityType: PendingEntityType, itemId: String): String {
            return "${entityType.name}:${itemId.trim()}"
        }

        fun calculateBackoffMs(retryCount: Int): Long {
            val shift = retryCount.coerceIn(0, 6)
            return (BASE_BACKOFF_MS * (1L shl shift)).coerceAtMost(MAX_BACKOFF_MS)
        }

        fun buildDeterministicPhotoClientId(
            scopeKey: String,
            itemId: String,
            slotIndex: Int,
            uriOrPath: String
        ): String {
            val cleanScope = scopeKey.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(24)
            val cleanId = itemId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32)
            val hash = abs(uriOrPath.trim().hashCode()).toString(36)
            return "foto_${cleanScope}_${cleanId}_s${slotIndex}_$hash"
        }
    }
}
