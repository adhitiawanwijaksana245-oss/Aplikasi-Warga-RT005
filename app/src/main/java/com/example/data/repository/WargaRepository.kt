package com.example.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.example.data.local.AppDatabase
import com.example.data.local.AspirasiEntity
import com.example.data.local.GaleriEntity
import com.example.data.local.KasEntity
import com.example.data.model.*
import com.example.data.source.GoogleSheetsService
import com.example.data.sync.FirestoreSyncState
import com.example.data.sync.PendingEntityType
import com.example.data.sync.PendingProcessSummary
import com.example.data.sync.PendingUploadProcessor
import com.example.data.sync.PendingUploadQueue
import com.example.data.sync.PendingUploadTask
import com.example.data.sync.RoomFirestoreSyncManager
import com.example.util.BackgroundSyncScheduler
import com.example.util.ScriptSyncDiagnostics
import com.example.util.SyncHealthState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class WargaRepository(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE)
    private val sheetsService = GoogleSheetsService()
    private val appDatabase = AppDatabase.getDatabase(context)
    private val kasDao = appDatabase.kasDao()
    private val aspirasiDao = appDatabase.aspirasiDao()
    private val galeriDao = appDatabase.galeriDao()
    val syncManager = RoomFirestoreSyncManager(context, appDatabase)
    val firestoreSyncState: StateFlow<FirestoreSyncState> = syncManager.syncState

    private val repositoryScope = CoroutineScope(Dispatchers.IO)

    private val _kasList = MutableStateFlow<List<KasItem>>(emptyList())
    val kasList: StateFlow<List<KasItem>> = _kasList.asStateFlow()

    private val _rolling12List = MutableStateFlow<List<KasMonthlyRecap>>(emptyList())
    val rolling12List: StateFlow<List<KasMonthlyRecap>> = _rolling12List.asStateFlow()

    private val _rekapBulananList = MutableStateFlow<List<KasMonthlyRecap>>(emptyList())
    val rekapBulananList: StateFlow<List<KasMonthlyRecap>> = _rekapBulananList.asStateFlow()

    private val _kasSummaryTotals = MutableStateFlow(KasSummaryTotals())
    val kasSummaryTotals: StateFlow<KasSummaryTotals> = _kasSummaryTotals.asStateFlow()

    @Volatile
    private var cachedRemoteRekapBulanan: List<KasMonthlyRecap> = emptyList()
    @Volatile
    private var cachedRemoteRolling12: List<KasMonthlyRecap> = emptyList()
    @Volatile
    private var cachedRemoteSummary: KasSummaryTotals? = null

    private val _pengurusList = MutableStateFlow<List<PengurusItem>>(emptyList())
    val pengurusList: StateFlow<List<PengurusItem>> = _pengurusList.asStateFlow()

    private val _undanganList = MutableStateFlow<List<UndanganItem>>(emptyList())
    val undanganList: StateFlow<List<UndanganItem>> = _undanganList.asStateFlow()

    private val _galeriList = MutableStateFlow<List<GaleriItem>>(emptyList())
    val galeriList: StateFlow<List<GaleriItem>> = _galeriList.asStateFlow()

    private val _aspirasiList = MutableStateFlow<List<AspirasiItem>>(emptyList())
    val aspirasiList: StateFlow<List<AspirasiItem>> = _aspirasiList.asStateFlow()

    private val _inventarisList = MutableStateFlow<List<InventarisItem>>(emptyList())
    val inventarisList: StateFlow<List<InventarisItem>> = _inventarisList.asStateFlow()

    private val _userRole = MutableStateFlow<UserRole>(UserRole.WARGA)
    val userRole: StateFlow<UserRole> = _userRole.asStateFlow()

    private val _currentPengurusAccount = MutableStateFlow<PengurusAccount?>(null)
    val currentPengurusAccount: StateFlow<PengurusAccount?> = _currentPengurusAccount.asStateFlow()

    private val _activeRoleDisplayName = MutableStateFlow("Warga")
    val activeRoleDisplayName: StateFlow<String> = _activeRoleDisplayName.asStateFlow()

    private val _pengurusAccounts = MutableStateFlow<List<PengurusAccount>>(loadPengurusAccountsFromPrefs())
    val pengurusAccounts: StateFlow<List<PengurusAccount>> = _pengurusAccounts.asStateFlow()

    private val _splashDurationMs = MutableStateFlow<Long>(loadSplashDurationFromPrefs())
    val splashDurationMs: StateFlow<Long> = _splashDurationMs.asStateFlow()

    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing.asStateFlow()

    private val _syncMessage = MutableStateFlow<String?>("Menghubungkan ke Spreadsheet: Aplikasi_Warga...")
    val syncMessage: StateFlow<String?> = _syncMessage.asStateFlow()

    private val _needsScriptUpdate = MutableStateFlow(false)
    val needsScriptUpdate: StateFlow<Boolean> = _needsScriptUpdate.asStateFlow()

    private val _sheetUrl = MutableStateFlow<String>(
        prefs.getString("sheet_web_app_url", "")
            ?.trim()
            ?.takeIf { it.contains("script.google.com/macros/s/") }
            ?: com.example.data.source.GoogleAppsScriptTemplate.EMBEDDED_WEB_APP_URL
    )
    val sheetUrl: StateFlow<String> = _sheetUrl.asStateFlow()

    private val syncMutex = Mutex()
    val pendingUploadQueue = PendingUploadQueue(context)
    val pendingUploadTasks: StateFlow<List<PendingUploadTask>> = pendingUploadQueue.pendingTasks
    val pendingUploadCount: StateFlow<Int> = pendingUploadQueue.pendingCount
    private val _isRetryingPendingUploads = MutableStateFlow(false)
    val isRetryingPendingUploads: StateFlow<Boolean> = _isRetryingPendingUploads.asStateFlow()

    @Volatile
    private var syncHealthState = SyncHealthState()
    @Volatile
    private var lastSuccessfulSyncTimeMs: Long = 0L

    private val activeMutationCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val photoUploadSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val localUnsyncedGaleriIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val knownGaleriSheetRowIds = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val knownGaleriSheetPhotos = java.util.concurrent.ConcurrentHashMap<String, String>()

    sealed class AuthorityLoginResult {
        data class Success(val role: UserRole, val pengurusAccount: PengurusAccount? = null) : AuthorityLoginResult()
        data class Failure(val message: String, val isDisabledAccount: Boolean = false) : AuthorityLoginResult()
    }

    companion object {
        private const val TAG = "WargaRepository"
        const val ADMIN_UTAMA_USERNAME = "Adhit"
        const val ADMIN_UTAMA_PASSWORD = "080309"
        const val ADMIN_UTAMA_DISPLAY_NAME = "Adithiawan Wijaksana"
        const val ADMIN_CHANGE_PASSWORD_KEY = "Amm080309"
        private const val PREF_KEY_ADMIN_PASSWORD = "admin_authority_password"
        private const val PREF_KEY_SHEET_SYNC_KEY = "sheet_sync_key"
        private const val INTERNAL_SHEET_SYNC_KEY = "005011"
        private const val PREF_KEY_PENGURUS_ACCOUNTS = "pengurus_accounts_json"
        private const val PREF_KEY_SPLASH_DURATION_MS = "splash_duration_ms"
        private const val PREF_KEY_ACTIVE_ROLE = "active_session_role"
        private const val PREF_KEY_SESSION_LOGGED_IN = "active_session_logged_in"
        private const val PREF_KEY_ACTIVE_PENGURUS_ID = "active_session_pengurus_id"
        private const val PREF_KEY_ACTIVE_PENGURUS_USERNAME = "active_session_pengurus_username"
        private const val PREF_KEY_ACTIVE_PENGURUS_NAMA_ASLI = "active_session_pengurus_nama_asli"
        const val DEFAULT_SPLASH_DURATION_MS = 2000L
        const val MIN_SPLASH_DURATION_MS = 1000L
        const val MAX_SPLASH_DURATION_MS = 15000L

        fun clampSplashDurationMs(durationMs: Long): Long {
            return durationMs.coerceIn(MIN_SPLASH_DURATION_MS, MAX_SPLASH_DURATION_MS)
        }

        fun resolveAdminDisplayName(pengurusList: List<PengurusItem>): String {
            val profileById = pengurusList.firstOrNull {
                it.id.equals("PGR-01", ignoreCase = true) && it.nama.contains("adhit", ignoreCase = true)
            }
            val profileByName = profileById ?: pengurusList.firstOrNull {
                it.nama.contains("adhit", ignoreCase = true)
            }
            return profileByName?.nama?.trim().orEmpty().ifBlank { ADMIN_UTAMA_DISPLAY_NAME }
        }

        fun resolveRoleDisplayName(
            role: UserRole,
            activePengurus: PengurusAccount?,
            pengurusAccounts: List<PengurusAccount>,
            pengurusList: List<PengurusItem>
        ): String {
            return when (role) {
                UserRole.WARGA -> "Warga"
                UserRole.ADMIN_UTAMA -> resolveAdminDisplayName(pengurusList)
                UserRole.PENGURUS -> {
                    val liveAcc = activePengurus?.let { active ->
                        pengurusAccounts.firstOrNull {
                            it.id == active.id || it.username.trim().equals(active.username.trim(), ignoreCase = true)
                        } ?: active
                    }
                    liveAcc?.namaAsli?.trim().orEmpty()
                        .ifBlank { liveAcc?.username?.trim().orEmpty() }
                        .ifBlank { "Pengurus" }
                }
            }
        }

        fun resolveAuthorityLogin(
            username: String,
            password: String,
            pengurusAccounts: List<PengurusAccount>,
            adminPassword: String = ADMIN_UTAMA_PASSWORD
        ): AuthorityLoginResult {
            val cleanUser = username.trim()
            val cleanPass = password.trim()
            if (cleanPass.isBlank()) {
                return AuthorityLoginResult.Failure("Lupa ya Broooo.....!")
            }
            val isAdminUsername = cleanUser.equals(ADMIN_UTAMA_USERNAME, ignoreCase = true) ||
                cleanUser.equals("admin", ignoreCase = true) ||
                cleanUser.isBlank()
            if (cleanPass == adminPassword.trim() && isAdminUsername) {
                return AuthorityLoginResult.Success(UserRole.ADMIN_UTAMA, null)
            }
            if (cleanUser.isNotBlank()) {
                val matchedAccount = pengurusAccounts.firstOrNull { account ->
                    account.username.trim().equals(cleanUser, ignoreCase = true) && account.password == cleanPass
                }
                if (matchedAccount != null) {
                    return if (matchedAccount.aktif) {
                        AuthorityLoginResult.Success(UserRole.PENGURUS, matchedAccount)
                    } else {
                        AuthorityLoginResult.Failure(
                            message = "Akun pengurus ini sedang dinonaktifkan oleh Admin.",
                            isDisabledAccount = true
                        )
                    }
                }
            }
            return AuthorityLoginResult.Failure("Lupa ya Broooo.....!")
        }

        fun resolveRealResponderName(
            item: AspirasiItem,
            pengurusAccounts: List<PengurusAccount>
        ): String {
            if (item.penanggapUsername.equals("Admin", ignoreCase = true) ||
                item.penanggapUsername.equals(ADMIN_UTAMA_USERNAME, ignoreCase = true)
            ) {
                return item.penanggapNamaAsli.ifBlank { ADMIN_UTAMA_DISPLAY_NAME }
            }
            val liveAccount = pengurusAccounts.firstOrNull {
                item.penanggapUsername.isNotBlank() && it.username.trim().equals(item.penanggapUsername.trim(), ignoreCase = true)
            }
            return liveAccount?.namaAsli?.takeIf { it.isNotBlank() }
                ?: item.penanggapNamaAsli.takeIf { it.isNotBlank() }
                ?: ""
        }
    }

    init {
        loadFromCache()
        if (_kasList.value.isEmpty()) {
            loadInitialDummyData()
        }
        restorePersistedSession()
        refreshKasRecapDerivedState()
        com.example.util.ReminderScheduler.syncAlarmsAndCheckDue(context, _undanganList.value)
        observeRoomDatabase()
        observeRemoteSecurityConfig()
        registerNetworkRecoveryCallback()
        repositoryScope.launch {
            syncManager.ensureRealtimeSyncConnected()
            if (_sheetUrl.value.isNotBlank()) {
                if (pendingUploadQueue.hasPendingTasks()) {
                    processPendingUploadQueue(forceImmediate = true)
                }
                val firstAttempt = syncWithSheet(force = true)
                if (firstAttempt.isFailure || (!GoogleSheetsService.isLocalTestUrl(_sheetUrl.value) && _inventarisList.value.isEmpty())) {
                    delay(2000)
                    syncWithSheet(force = true)
                }
            }
        }
        // Loop auto-retry bertahap untuk antrean kirim ulang lokal saat ada koneksi internet
        repositoryScope.launch {
            while (true) {
                delay(10_000L)
                if (_sheetUrl.value.isNotBlank() &&
                    pendingUploadQueue.hasPendingTasks() &&
                    activeMutationCount.get() == 0
                ) {
                    processPendingUploadQueue(forceImmediate = false)
                }
            }
        }
    }

    private fun registerNetworkRecoveryCallback() {
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (pendingUploadQueue.hasPendingTasks() && _sheetUrl.value.isNotBlank()) {
                        pendingUploadQueue.resetBackoffForAll()
                        repositoryScope.launch {
                            delay(600L)
                            val summary = processPendingUploadQueue(forceImmediate = true)
                            if (summary.succeededCount > 0) {
                                syncWithSheet(force = true)
                            }
                        }
                    }
                }
            })
        } catch (_: Exception) {
        }
    }

    private fun observeRoomDatabase() {
        // Observe reactive Room Flow for Kas RT
        repositoryScope.launch {
            kasDao.getAllKasFlow().collect { entities ->
                if (entities.isNotEmpty()) {
                    val items = recalculateKasBalances(entities.map { it.toKasItem() })
                    _kasList.value = items
                    refreshKasRecapDerivedState()
                    saveKasToCache(items)
                }
            }
        }

        // Observe reactive Room Flow for Aspirasi
        repositoryScope.launch {
            aspirasiDao.getAllAspirasiFlow().collect { entities ->
                if (entities.isNotEmpty()) {
                    val items = entities.map { it.toAspirasiItem() }
                        .filterNot { it.nama.contains("Mulyadi") || it.nama.contains("Siti Fatimah") || it.nama.contains("Blok B") }
                    if (items.isNotEmpty()) {
                        _aspirasiList.value = items
                        saveAspirasiToCache(items)
                    }
                }
            }
        }

        // Observe reactive Room Flow for Galeri
        repositoryScope.launch {
            galeriDao.getAllGaleriFlow().collect { entities ->
                if (entities.isNotEmpty()) {
                    val items = com.example.util.GaleriMultiPhotoHelper.mergeGroupedGaleriRows(
                        entities.map { it.toGaleriItem() }
                    ).filter { item ->
                        val photos = item.fotoSlots
                        photos.isEmpty() || !photos.all { uri ->
                            uri.startsWith("file://") && !java.io.File(android.net.Uri.parse(uri).path ?: "").exists()
                        }
                    }
                    if (items.isNotEmpty()) {
                        _galeriList.value = items
                        saveGaleriToCache(items)
                    }
                }
            }
        }
    }

    private fun observeRemoteSecurityConfig() {
        repositoryScope.launch {
            syncManager.remotePengurusAccounts.collect { remoteAccounts ->
                if (remoteAccounts != null) {
                    _pengurusAccounts.value = remoteAccounts
                    savePengurusAccountsToPrefs(remoteAccounts)
                    enforceActiveSessionConstraint(remoteAccounts)
                }
            }
        }
        repositoryScope.launch {
            syncManager.remoteSplashDurationMs.collect { remoteDuration ->
                if (remoteDuration != null) {
                    val clamped = clampSplashDurationMs(remoteDuration)
                    _splashDurationMs.value = clamped
                    prefs.edit().putLong(PREF_KEY_SPLASH_DURATION_MS, clamped).apply()
                }
            }
        }
        repositoryScope.launch {
            syncManager.remoteSheetWebAppUrl.collect { remoteUrl ->
                val cleanRemote = remoteUrl?.trim().orEmpty()
                if (cleanRemote.contains("script.google.com/macros/s/") &&
                    !GoogleSheetsService.isLocalTestUrl(_sheetUrl.value) &&
                    cleanRemote != _sheetUrl.value
                ) {
                    updateSheetUrlOnly(cleanRemote, propagateToCloud = false)
                    syncWithSheet(force = true)
                }
            }
        }
    }

    private fun refreshActiveRoleDisplayName() {
        _activeRoleDisplayName.value = resolveRoleDisplayName(
            role = _userRole.value,
            activePengurus = _currentPengurusAccount.value,
            pengurusAccounts = _pengurusAccounts.value,
            pengurusList = _pengurusList.value
        )
    }

    private fun persistActiveSession(role: UserRole, pengurusAccount: PengurusAccount?) {
        val editor = prefs.edit()
        if (role == UserRole.WARGA) {
            editor.putBoolean(PREF_KEY_SESSION_LOGGED_IN, false)
            editor.putString(PREF_KEY_ACTIVE_ROLE, UserRole.WARGA.name)
            editor.remove(PREF_KEY_ACTIVE_PENGURUS_ID)
            editor.remove(PREF_KEY_ACTIVE_PENGURUS_USERNAME)
            editor.remove(PREF_KEY_ACTIVE_PENGURUS_NAMA_ASLI)
        } else {
            editor.putBoolean(PREF_KEY_SESSION_LOGGED_IN, true)
            editor.putString(PREF_KEY_ACTIVE_ROLE, role.name)
            if (role == UserRole.PENGURUS && pengurusAccount != null) {
                editor.putString(PREF_KEY_ACTIVE_PENGURUS_ID, pengurusAccount.id)
                editor.putString(PREF_KEY_ACTIVE_PENGURUS_USERNAME, pengurusAccount.username)
                editor.putString(PREF_KEY_ACTIVE_PENGURUS_NAMA_ASLI, pengurusAccount.namaAsli)
            } else {
                editor.remove(PREF_KEY_ACTIVE_PENGURUS_ID)
                editor.remove(PREF_KEY_ACTIVE_PENGURUS_USERNAME)
                editor.remove(PREF_KEY_ACTIVE_PENGURUS_NAMA_ASLI)
            }
        }
        editor.commit()
    }

    private fun restorePersistedSession() {
        val isLoggedIn = prefs.getBoolean(PREF_KEY_SESSION_LOGGED_IN, false)
        val savedRoleName = prefs.getString(PREF_KEY_ACTIVE_ROLE, UserRole.WARGA.name).orEmpty()
        val parsedRole = UserRole.entries.firstOrNull { it.name == savedRoleName } ?: UserRole.WARGA
        if (!isLoggedIn || parsedRole == UserRole.WARGA) {
            _userRole.value = UserRole.WARGA
            _currentPengurusAccount.value = null
            refreshActiveRoleDisplayName()
            return
        }
        when (parsedRole) {
            UserRole.ADMIN_UTAMA -> {
                _userRole.value = UserRole.ADMIN_UTAMA
                _currentPengurusAccount.value = null
            }
            UserRole.PENGURUS -> {
                val savedId = prefs.getString(PREF_KEY_ACTIVE_PENGURUS_ID, "").orEmpty().trim()
                val savedUsername = prefs.getString(PREF_KEY_ACTIVE_PENGURUS_USERNAME, "").orEmpty().trim()
                val savedNamaAsli = prefs.getString(PREF_KEY_ACTIVE_PENGURUS_NAMA_ASLI, "").orEmpty().trim()
                val accounts = _pengurusAccounts.value
                val matched = accounts.firstOrNull { acc ->
                    (savedId.isNotBlank() && acc.id == savedId) ||
                        (savedUsername.isNotBlank() && acc.username.trim().equals(savedUsername, ignoreCase = true))
                }
                val hasStoredAccountsList = prefs.contains(PREF_KEY_PENGURUS_ACCOUNTS)
                when {
                    matched != null && matched.aktif -> {
                        _userRole.value = UserRole.PENGURUS
                        _currentPengurusAccount.value = matched
                    }
                    matched != null && !matched.aktif -> {
                        _userRole.value = UserRole.WARGA
                        _currentPengurusAccount.value = null
                        persistActiveSession(UserRole.WARGA, null)
                    }
                    hasStoredAccountsList || savedUsername.isBlank() -> {
                        _userRole.value = UserRole.WARGA
                        _currentPengurusAccount.value = null
                        persistActiveSession(UserRole.WARGA, null)
                    }
                    else -> {
                        _userRole.value = UserRole.PENGURUS
                        _currentPengurusAccount.value = PengurusAccount(
                            id = savedId.ifBlank { "ACC-$savedUsername" },
                            namaAsli = savedNamaAsli,
                            username = savedUsername,
                            password = "",
                            aktif = true
                        )
                    }
                }
            }
            UserRole.WARGA -> {
                _userRole.value = UserRole.WARGA
                _currentPengurusAccount.value = null
            }
        }
        refreshActiveRoleDisplayName()
        applySyncHealthEvaluation()
    }

    private fun enforceActiveSessionConstraint(accounts: List<PengurusAccount>) {
        if (_userRole.value == UserRole.PENGURUS) {
            val activeAcc = _currentPengurusAccount.value
            val latest = if (activeAcc != null) {
                accounts.firstOrNull {
                    it.id == activeAcc.id || it.username.equals(activeAcc.username, ignoreCase = true)
                }
            } else null
            if (latest == null || !latest.aktif) {
                _currentPengurusAccount.value = null
                _userRole.value = UserRole.WARGA
                persistActiveSession(UserRole.WARGA, null)
                refreshActiveRoleDisplayName()
                applySyncHealthEvaluation()
            } else {
                _currentPengurusAccount.value = latest
                persistActiveSession(UserRole.PENGURUS, latest)
                refreshActiveRoleDisplayName()
            }
        }
    }

    private fun loadPengurusAccountsFromPrefs(): List<PengurusAccount> {
        return try {
            val raw = prefs.getString(PREF_KEY_PENGURUS_ACCOUNTS, null).orEmpty()
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            val result = mutableListOf<PengurusAccount>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val username = obj.optString("username", "").trim()
                val password = obj.optString("password", "").trim()
                if (username.isBlank() || password.isBlank()) continue
                result.add(
                    PengurusAccount(
                        id = obj.optString("id", "ACC-$username"),
                        namaAsli = obj.optString("namaAsli", ""),
                        username = username,
                        password = password,
                        aktif = obj.optBoolean("aktif", true),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun savePengurusAccountsToPrefs(accounts: List<PengurusAccount>) {
        try {
            val arr = JSONArray()
            accounts.forEach { acc ->
                arr.put(
                    JSONObject().apply {
                        put("id", acc.id)
                        put("namaAsli", acc.namaAsli)
                        put("username", acc.username)
                        put("password", acc.password)
                        put("aktif", acc.aktif)
                        put("createdAt", acc.createdAt)
                    }
                )
            }
            prefs.edit().putString(PREF_KEY_PENGURUS_ACCOUNTS, arr.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun loadSplashDurationFromPrefs(): Long {
        val raw = prefs.getLong(PREF_KEY_SPLASH_DURATION_MS, DEFAULT_SPLASH_DURATION_MS)
        return clampSplashDurationMs(raw)
    }

    private fun getAdminPassword(): String {
        return prefs.getString(PREF_KEY_ADMIN_PASSWORD, ADMIN_UTAMA_PASSWORD)?.trim().orEmpty()
            .ifBlank { ADMIN_UTAMA_PASSWORD }
    }

    private fun getSheetSyncKey(): String {
        return prefs.getString(PREF_KEY_SHEET_SYNC_KEY, null)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: INTERNAL_SHEET_SYNC_KEY
    }

    fun updateSheetUrlOnly(url: String, propagateToCloud: Boolean = true) {
        val cleanUrl = url.trim().ifBlank { com.example.data.source.GoogleAppsScriptTemplate.EMBEDDED_WEB_APP_URL }
        val changed = cleanUrl != _sheetUrl.value
        prefs.edit().putString("sheet_web_app_url", cleanUrl).apply()
        _sheetUrl.value = cleanUrl
        sheetsService.resetCapabilityCache()
        if (propagateToCloud &&
            _userRole.value == UserRole.ADMIN_UTAMA &&
            cleanUrl.contains("script.google.com/macros/s/")
        ) {
            repositoryScope.launch {
                syncManager.saveSheetWebAppUrl(cleanUrl)
            }
        }
        if (changed) {
            syncHealthState = SyncHealthState()
            lastSuccessfulSyncTimeMs = 0L
            applySyncHealthEvaluation()
        }
    }

    fun setSheetUrl(url: String) {
        updateSheetUrlOnly(url)
        repositoryScope.launch {
            syncWithSheet(force = true)
        }
    }

    private fun applySyncHealthEvaluation() {
        val eval = ScriptSyncDiagnostics.evaluateSyncHealth(syncHealthState, _userRole.value)
        _needsScriptUpdate.value = eval.needsScriptUpdate
        _syncMessage.value = eval.statusMessage
    }

    fun verifyAuthority(username: String, password: String): AuthorityLoginResult {
        val result = resolveAuthorityLogin(
            username = username,
            password = password,
            pengurusAccounts = _pengurusAccounts.value,
            adminPassword = getAdminPassword()
        )
        if (result is AuthorityLoginResult.Success) {
            _userRole.value = result.role
            _currentPengurusAccount.value = result.pengurusAccount
            persistActiveSession(result.role, result.pengurusAccount)
            refreshActiveRoleDisplayName()
            applySyncHealthEvaluation()
        }
        return result
    }

    fun setRole(role: UserRole) {
        _userRole.value = role
        if (role != UserRole.PENGURUS) {
            _currentPengurusAccount.value = null
        }
        persistActiveSession(role, if (role == UserRole.PENGURUS) _currentPengurusAccount.value else null)
        refreshActiveRoleDisplayName()
        applySyncHealthEvaluation()
    }

    fun lockToWargaMode() {
        setRole(UserRole.WARGA)
    }

    fun savePengurusAccount(account: PengurusAccount): Pair<Boolean, String> {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return Pair(false, "Hanya Admin Induk yang dapat mengelola akun pengurus.")
        }
        val cleanNamaAsli = account.namaAsli.trim()
        val cleanUsername = account.username.trim()
        val cleanPassword = account.password.trim()
        if (cleanNamaAsli.isBlank()) return Pair(false, "Nama asli pengurus wajib diisi.")
        if (cleanUsername.isBlank()) return Pair(false, "Username pengurus wajib diisi.")
        if (cleanUsername.equals("admin", ignoreCase = true) ||
            cleanUsername.equals(ADMIN_UTAMA_USERNAME, ignoreCase = true)
        ) {
            return Pair(false, "Username '$cleanUsername' dicadangkan untuk Admin Induk.")
        }
        if (cleanPassword.isBlank()) return Pair(false, "Password pengurus wajib diisi.")

        val isEdit = account.id.isNotBlank() && _pengurusAccounts.value.any { it.id == account.id }
        val duplicate = _pengurusAccounts.value.any {
            it.id != account.id && it.username.trim().equals(cleanUsername, ignoreCase = true)
        }
        if (duplicate) {
            return Pair(false, "Username '$cleanUsername' sudah digunakan pengurus lain.")
        }

        val finalAccount = account.copy(
            id = if (account.id.isBlank()) "ACC-${System.currentTimeMillis()}" else account.id,
            namaAsli = cleanNamaAsli,
            username = cleanUsername,
            password = cleanPassword
        )
        val updated = _pengurusAccounts.value.toMutableList()
        if (isEdit) {
            val idx = updated.indexOfFirst { it.id == finalAccount.id }
            if (idx != -1) updated[idx] = finalAccount else updated.add(finalAccount)
        } else {
            updated.add(0, finalAccount)
        }
        _pengurusAccounts.value = updated
        savePengurusAccountsToPrefs(updated)
        repositoryScope.launch {
            syncManager.saveAppSecurityConfig(updated, _splashDurationMs.value)
        }
        return Pair(
            true,
            if (isEdit) "Akun pengurus '${finalAccount.namaAsli}' diperbarui." else "Akun pengurus '${finalAccount.namaAsli}' berhasil dibuat."
        )
    }

    fun togglePengurusAccountActive(accountId: String, aktif: Boolean): Pair<Boolean, String> {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return Pair(false, "Hanya Admin Induk yang dapat mengubah status akun pengurus.")
        }
        val updated = _pengurusAccounts.value.map { acc ->
            if (acc.id == accountId) acc.copy(aktif = aktif) else acc
        }
        _pengurusAccounts.value = updated
        savePengurusAccountsToPrefs(updated)
        repositoryScope.launch {
            syncManager.saveAppSecurityConfig(updated, _splashDurationMs.value)
        }
        val targetName = updated.firstOrNull { it.id == accountId }?.namaAsli ?: "Pengurus"
        return Pair(true, if (aktif) "Akun '$targetName' diaktifkan." else "Akun '$targetName' dinonaktifkan.")
    }

    fun deletePengurusAccount(accountId: String): Pair<Boolean, String> {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return Pair(false, "Hanya Admin Induk yang dapat menghapus akun pengurus.")
        }
        val targetName = _pengurusAccounts.value.firstOrNull { it.id == accountId }?.namaAsli ?: "Pengurus"
        val updated = _pengurusAccounts.value.filterNot { it.id == accountId }
        _pengurusAccounts.value = updated
        savePengurusAccountsToPrefs(updated)
        repositoryScope.launch {
            syncManager.saveAppSecurityConfig(updated, _splashDurationMs.value)
        }
        return Pair(true, "Akun '$targetName' berhasil dihapus.")
    }

    fun updateSplashDurationMs(durationMs: Long): Pair<Boolean, String> {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return Pair(false, "Hanya Admin Induk yang dapat mengatur durasi Splash Screen.")
        }
        val clamped = clampSplashDurationMs(durationMs)
        _splashDurationMs.value = clamped
        prefs.edit().putLong(PREF_KEY_SPLASH_DURATION_MS, clamped).apply()
        repositoryScope.launch {
            syncManager.saveAppSecurityConfig(_pengurusAccounts.value, clamped)
        }
        val seconds = clamped / 1000L
        return Pair(true, "Durasi layar pembuka diatur menjadi $seconds detik.")
    }

    fun verifyChangePasswordAccess(masterPassword: String): Boolean {
        return masterPassword == ADMIN_CHANGE_PASSWORD_KEY
    }

    fun changePassword(masterPassword: String, newPass: String): Boolean {
        if (masterPassword == ADMIN_CHANGE_PASSWORD_KEY && newPass.isNotBlank()) {
            val cleanPass = newPass.trim()
            prefs.edit().putString(PREF_KEY_ADMIN_PASSWORD, cleanPass).apply()
            return true
        }
        return false
    }

    private fun pickPreservedPhoto(remotePhoto: String, localPhoto: String?): String {
        if (remotePhoto.isNotBlank()) return remotePhoto
        val local = localPhoto?.trim().orEmpty()
        if (local.isBlank()) return ""
        return if (com.example.util.PhotoStorageHelper.getDisplayModel(local) != "") local else ""
    }

    private fun pickPreservedMultiPhoto(remotePhoto: String, localPhoto: String?): String {
        val remoteParts = remotePhoto.split(",").map { it.trim() }.filter { it.isNotBlank() }
        val localParts = localPhoto.orEmpty().split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() && com.example.util.PhotoStorageHelper.getDisplayModel(it) != "" }
        if (remoteParts.isEmpty()) {
            return localParts.joinToString(",")
        }
        if (localParts.size > remoteParts.size && remoteParts.all { it in localParts }) {
            return localParts.joinToString(",")
        }
        return remoteParts.joinToString(",")
    }

    suspend fun retryPendingUploadsNow(): PendingProcessSummary = withContext(Dispatchers.IO) {
        pendingUploadQueue.resetBackoffForAll()
        val summary = processPendingUploadQueue(forceImmediate = true)
        if (summary.succeededCount > 0 && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        summary
    }

    suspend fun processPendingUploadQueue(forceImmediate: Boolean = false): PendingProcessSummary = withContext(Dispatchers.IO) {
        val url = _sheetUrl.value
        if (url.isBlank() || !pendingUploadQueue.hasPendingTasks()) {
            return@withContext PendingProcessSummary(remainingCount = pendingUploadQueue.getDueTasks(includeNotDue = true).size)
        }
        _isRetryingPendingUploads.value = true
        try {
            val summary = PendingUploadProcessor.processDueTasks(
                context = context,
                queue = pendingUploadQueue,
                sheetsService = sheetsService,
                sheetUrl = url,
                syncKey = getSheetSyncKey(),
                forceImmediate = forceImmediate
            )
            applyPendingProcessSummary(summary)
            summary
        } finally {
            _isRetryingPendingUploads.value = false
        }
    }

    private suspend fun applyPendingProcessSummary(summary: PendingProcessSummary) {
        var changed = false

        if (summary.updatedGaleriItems.isNotEmpty() || summary.syncedGaleriItems.isNotEmpty()) {
            val byId = LinkedHashMap<String, GaleriItem>()
            _galeriList.value.forEach { byId[it.id] = it }
            summary.updatedGaleriItems.forEach { byId[it.id] = it }
            summary.syncedGaleriItems.forEach { item ->
                byId[item.id] = item
                localUnsyncedGaleriIds.remove(item.id)
                knownGaleriSheetRowIds[item.id] = listOf(item.id)
                knownGaleriSheetPhotos[item.id] = item.foto
                if (!syncManager.isFirebaseConfigured()) {
                    syncManager.markGaleriSynced(item)
                }
            }
            _galeriList.value = byId.values.toList()
            changed = true
        }

        if (summary.updatedAspirasiItems.isNotEmpty() || summary.syncedAspirasiItems.isNotEmpty()) {
            val byId = LinkedHashMap<String, AspirasiItem>()
            _aspirasiList.value.forEach { byId[it.id] = it }
            summary.updatedAspirasiItems.forEach { byId[it.id] = it }
            summary.syncedAspirasiItems.forEach { item ->
                byId[item.id] = item
                if (!syncManager.isFirebaseConfigured()) {
                    syncManager.markAspirasiSynced(item)
                }
            }
            _aspirasiList.value = byId.values.toList()
            changed = true
        }

        if (summary.updatedKasItems.isNotEmpty() || summary.syncedKasItems.isNotEmpty()) {
            val byId = LinkedHashMap<String, KasItem>()
            _kasList.value.forEach { byId[it.id] = it }
            summary.updatedKasItems.forEach { byId[it.id] = it }
            summary.syncedKasItems.forEach { byId[it.id] = it }
            _kasList.value = recalculateKasBalances(byId.values.toList())
            refreshKasRecapDerivedState()
            changed = true
        }

        if (summary.updatedPengurusItems.isNotEmpty() || summary.syncedPengurusItems.isNotEmpty()) {
            val byId = LinkedHashMap<String, PengurusItem>()
            _pengurusList.value.forEach { byId[it.id] = it }
            summary.updatedPengurusItems.forEach { byId[it.id] = it }
            summary.syncedPengurusItems.forEach { byId[it.id] = it }
            _pengurusList.value = byId.values.toList()
            refreshActiveRoleDisplayName()
            changed = true
        }

        if (summary.updatedUndanganItems.isNotEmpty() || summary.syncedUndanganItems.isNotEmpty()) {
            val byId = LinkedHashMap<String, UndanganItem>()
            _undanganList.value.forEach { byId[it.id] = it }
            summary.updatedUndanganItems.forEach { byId[it.id] = it }
            summary.syncedUndanganItems.forEach { byId[it.id] = it }
            _undanganList.value = byId.values.toList()
            changed = true
        }

        if (summary.updatedInventarisItems.isNotEmpty() || summary.syncedInventarisItems.isNotEmpty()) {
            val current = _inventarisList.value.toMutableList()
            (summary.updatedInventarisItems + summary.syncedInventarisItems).forEach { updatedItem ->
                val idx = current.indexOfFirst {
                    (updatedItem.rowNumber >= 5 && it.rowNumber == updatedItem.rowNumber) ||
                        (it.no == updatedItem.no && it.keterangan.equals(updatedItem.keterangan, ignoreCase = true))
                }
                if (idx != -1) {
                    current[idx] = updatedItem
                }
            }
            _inventarisList.value = current.sortedBy { it.no }
            changed = true
        }

        if (changed) {
            saveToCache()
        }
    }

    // --- REALTIME SYNC WITH GOOGLE SHEETS ---
    suspend fun refreshIfStaleOrUnverified(minIntervalMs: Long = 4000L) {
        syncManager.ensureRealtimeSyncConnected()
        if (_sheetUrl.value.isNotBlank() && pendingUploadQueue.hasPendingTasks()) {
            processPendingUploadQueue(forceImmediate = false)
        }
        val elapsed = System.currentTimeMillis() - lastSuccessfulSyncTimeMs
        if (!syncHealthState.hasVerifiedScriptStatus || !syncHealthState.lastSyncSucceeded || elapsed >= minIntervalMs) {
            syncWithSheet(force = false)
        }
    }

    suspend fun refreshOnModeSwitch() {
        applySyncHealthEvaluation()
        syncManager.ensureRealtimeSyncConnected()
        try {
            syncManager.flushPendingSync()
        } catch (_: Exception) {}
        if (_sheetUrl.value.isNotBlank()) {
            if (pendingUploadQueue.hasPendingTasks()) {
                processPendingUploadQueue(forceImmediate = true)
            }
            syncWithSheet(force = true)
        }
    }

    suspend fun syncWithSheet(force: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        if (_sheetUrl.value.isNotBlank() && pendingUploadQueue.hasPendingTasks() && activeMutationCount.get() == 0) {
            processPendingUploadQueue(forceImmediate = force)
        }
        syncMutex.withLock {
            syncManager.ensureRealtimeSyncConnected()
            val url = _sheetUrl.value
            if (url.isBlank()) {
                syncHealthState = syncHealthState.copy(isSyncing = false, lastSyncSucceeded = true)
                applySyncHealthEvaluation()
                return@withLock Result.success(Unit)
            }
            if (activeMutationCount.get() > 0) {
                return@withLock Result.success(Unit)
            }
            if (!force &&
                syncHealthState.hasVerifiedScriptStatus &&
                syncHealthState.lastSyncSucceeded &&
                (System.currentTimeMillis() - lastSuccessfulSyncTimeMs) < 1500L
            ) {
                return@withLock Result.success(Unit)
            }

            try {
                syncManager.flushPendingSync()
            } catch (_: Exception) {}

            _isSyncing.value = true
            syncHealthState = syncHealthState.copy(isSyncing = true)
            applySyncHealthEvaluation()
            try {
                val response = sheetsService.fetchAllData(url)
                if (activeMutationCount.get() > 0) {
                    syncHealthState = syncHealthState.copy(isSyncing = false)
                    applySyncHealthEvaluation()
                    return@withLock Result.success(Unit)
                }

                val existingKasById = _kasList.value.associateBy { it.id }
                val existingPgrById = _pengurusList.value.associateBy { it.id }
                val existingUndById = _undanganList.value.associateBy { it.id }
                val existingGalById = _galeriList.value.associateBy { it.id }
                val existingAspById = _aspirasiList.value.associateBy { it.id }

                if (!response.rekapBulanan.isNullOrEmpty()) {
                    cachedRemoteRekapBulanan = com.example.util.KasRecapHelper.normalizeRecapList(response.rekapBulanan)
                }
                if (!response.rolling12.isNullOrEmpty()) {
                    cachedRemoteRolling12 = com.example.util.KasRecapHelper.normalizeRecapList(response.rolling12)
                }
                if (response.kasSummary != null) {
                    cachedRemoteSummary = response.kasSummary
                }

                response.kas?.let { rawKas ->
                    val cleanKas = rawKas.filter { it.keterangan.isNotBlank() || it.masuk > 0L || it.keluar > 0L }.map { item ->
                        val withDesc = if (item.keterangan.isBlank()) {
                            if (item.keluar > 0L) item.copy(keterangan = "Pengeluaran Operasional / Kas RT")
                            else item.copy(keterangan = "Iuran / Pemasukan Kas RT")
                        } else item
                        withDesc.copy(
                            periodeBulan = withDesc.periodeBulan.ifBlank {
                                com.example.util.KasRecapHelper.resolvePeriodeKey("", withDesc.tanggal)
                            },
                            buktiFoto = pickPreservedPhoto(withDesc.buktiFoto, existingKasById[withDesc.id]?.buktiFoto)
                        )
                    }
                    val pendingKas = try {
                        kasDao.getPendingSyncKas()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val pendingDeleteKas = pendingKas.filter { it.syncStatus == KasEntity.SYNC_STATUS_PENDING_DELETE }
                    val pendingDeleteKasIds = pendingDeleteKas.map { it.id }.toSet()
                    val pendingUploadKas = pendingKas.filter { it.syncStatus == KasEntity.SYNC_STATUS_PENDING_UPLOAD }
                    val pendingUploadKasMap = pendingUploadKas.associateBy { it.id }

                    val remoteVisibleKas = cleanKas.filterNot { it.id in pendingDeleteKasIds }.map { remoteItem ->
                        pendingUploadKasMap[remoteItem.id]?.toKasItem() ?: remoteItem
                    }
                    val remoteVisibleIds = remoteVisibleKas.map { it.id }.toSet()
                    val extraPendingUploadKas = pendingUploadKas.filter { it.id !in remoteVisibleIds }
                    val mergedKas = remoteVisibleKas + extraPendingUploadKas.map { it.toKasItem() }

                    val recalculated = recalculateKasBalances(mergedKas)
                    _kasList.value = recalculated
                    saveKasToCache(recalculated)
                    try {
                        val recalculatedMap = recalculated.associateBy { it.id }
                        val entitiesToInsert = recalculated.map { kasItem ->
                            val status = if (kasItem.id in pendingUploadKasMap) {
                                KasEntity.SYNC_STATUS_PENDING_UPLOAD
                            } else {
                                KasEntity.SYNC_STATUS_SYNCED
                            }
                            KasEntity.fromKasItem(recalculatedMap[kasItem.id] ?: kasItem, status)
                        } + pendingDeleteKas
                        kasDao.clearAllKas()
                        if (entitiesToInsert.isNotEmpty()) {
                            kasDao.insertKasList(entitiesToInsert)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating kas Room DB: ${e.message}")
                    }
                }
                refreshKasRecapDerivedState(
                    remoteRekap = cachedRemoteRekapBulanan.ifEmpty { response.rekapBulanan },
                    remoteRolling12 = cachedRemoteRolling12.ifEmpty { response.rolling12 },
                    remoteSummary = response.kasSummary ?: cachedRemoteSummary
                )
                response.pengurus?.let { rawPgr ->
                    val cleanPgr = rawPgr.filter { it.nama.isNotBlank() || it.jabatan.isNotBlank() }.map { item ->
                        item.copy(foto = pickPreservedPhoto(item.foto, existingPgrById[item.id]?.foto))
                    }
                    _pengurusList.value = cleanPgr
                    refreshActiveRoleDisplayName()
                }
                response.undangan?.let { rawUnd ->
                    val cleanUnd = rawUnd.filter { it.judul.isNotBlank() }.map { item ->
                        item.copy(foto = pickPreservedPhoto(item.foto, existingUndById[item.id]?.foto))
                    }
                    _undanganList.value = cleanUnd
                }
                response.galeri?.let { rawGal ->
                    val validRows = rawGal.filter { it.judul.isNotBlank() }
                    val rowGroupsByBaseId = validRows.groupBy { com.example.util.GaleriMultiPhotoHelper.baseGaleriId(it.id) }
                    rowGroupsByBaseId.forEach { (baseId, group) ->
                        knownGaleriSheetRowIds[baseId] = group.map { it.id }
                    }

                    val preservedRows = validRows.map { item ->
                        val baseId = com.example.util.GaleriMultiPhotoHelper.baseGaleriId(item.id)
                        val partIdx = com.example.util.GaleriMultiPhotoHelper.partIndex(item.id)
                        val existingItem = existingGalById[item.id] ?: existingGalById[baseId]
                        val fallbackFromExisting = existingItem?.foto
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.filter { GaleriSheetColumns.isValidPhotoValue(it) }
                            ?.take(GaleriSheetColumns.MAX_PHOTO_SLOTS)
                            ?.let { parts ->
                                if (item.id == baseId && (rowGroupsByBaseId[baseId]?.size ?: 1) == 1) {
                                    parts.joinToString(",")
                                } else {
                                    parts.getOrNull(partIdx - 1) ?: ""
                                }
                            }
                        val fallbackPhoto = knownGaleriSheetPhotos[item.id] ?: fallbackFromExisting
                        val resolvedPhoto = pickPreservedMultiPhoto(item.foto, fallbackPhoto)
                        val cleanResolved = GaleriSheetColumns.splitPhotoSlots(resolvedPhoto).joinToString(",")
                        if (cleanResolved.isNotBlank()) {
                            knownGaleriSheetPhotos[item.id] = cleanResolved
                        }
                        item.copy(
                            foto = cleanResolved,
                            petugas = item.petugas.trim().ifBlank { existingItem?.petugas.orEmpty().trim() }
                        )
                    }

                    val mergedRemoteGal = com.example.util.GaleriMultiPhotoHelper.mergeGroupedGaleriRows(preservedRows)
                    val remoteGalById = mergedRemoteGal.associateBy { it.id }

                    val pendingGal = try {
                        galeriDao.getPendingSyncGaleri()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val pendingDeleteGal = pendingGal.filter { it.syncStatus == GaleriEntity.SYNC_STATUS_PENDING_DELETE }
                    val pendingDeleteGalIds = pendingDeleteGal.map { it.id }.toSet()
                    val pendingUploadGal = pendingGal.filter { it.syncStatus == GaleriEntity.SYNC_STATUS_PENDING_UPLOAD }
                    val stillPendingUploadGalMap = linkedMapOf<String, GaleriEntity>()

                    pendingUploadGal.forEach { entity ->
                        val localItem = entity.toGaleriItem()
                        val remoteItem = remoteGalById[localItem.id]
                        val remoteHasAllPhotos = remoteItem != null &&
                            remoteItem.fotoSlots.size >= localItem.fotoSlots.size &&
                            (localItem.fotoSlots.isEmpty() || remoteItem.fotoSlots.all { com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) })
                        if (remoteHasAllPhotos) {
                            // Remote Sheet sudah menyimpan versi terbaru; tandai sinkron
                        } else if (!syncManager.isFirebaseConfigured() && url.isNotBlank() &&
                            localItem.fotoSlots.all { com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) }
                        ) {
                            val fixedSlots = com.example.util.GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                                localItem.fotoSlots,
                                forSheet = true,
                                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
                            )
                            val payload = com.example.util.GaleriMultiPhotoHelper.buildCombinedRowPayload(localItem, fixedSlots)
                            val action = if (remoteItem != null) "edit" else "add"
                            val syncedNow = sheetsService.sendAction(
                                url,
                                action,
                                "Galeri",
                                getSheetSyncKey(),
                                payload,
                                if (remoteItem != null) localItem.id else null
                            )
                            if (syncedNow) {
                                stillPendingUploadGalMap[entity.id] = entity.copy(syncStatus = GaleriEntity.SYNC_STATUS_SYNCED)
                            } else {
                                stillPendingUploadGalMap[entity.id] = entity
                            }
                        } else {
                            stillPendingUploadGalMap[entity.id] = entity
                        }
                    }

                    val remoteBaseIds = mergedRemoteGal.map { it.id }.toSet()
                    localUnsyncedGaleriIds.removeAll(remoteBaseIds)
                    val remoteVisibleGal = mergedRemoteGal.filterNot { it.id in pendingDeleteGalIds }.map { remoteItem ->
                        stillPendingUploadGalMap[remoteItem.id]?.toGaleriItem() ?: remoteItem
                    }
                    val remoteVisibleGalIds = remoteVisibleGal.map { it.id }.toSet()
                    val extraPendingGal = stillPendingUploadGalMap.values
                        .filter { it.id !in remoteVisibleGalIds }
                        .map { it.toGaleriItem() }
                    val pendingMemGal = _galeriList.value.filter {
                        it.id in localUnsyncedGaleriIds &&
                            it.id !in remoteVisibleGalIds &&
                            it.id !in stillPendingUploadGalMap &&
                            it.id !in pendingDeleteGalIds
                    }
                    val finalGal = (pendingMemGal + extraPendingGal + remoteVisibleGal)
                        .distinctBy { it.id }

                    _galeriList.value = finalGal
                    saveGaleriToCache(finalGal)
                    try {
                        val entitiesToInsert = finalGal.map { galItem ->
                            val status = stillPendingUploadGalMap[galItem.id]?.syncStatus
                                ?: if (galItem.id in localUnsyncedGaleriIds) {
                                    GaleriEntity.SYNC_STATUS_PENDING_UPLOAD
                                } else {
                                    GaleriEntity.SYNC_STATUS_SYNCED
                                }
                            GaleriEntity.fromGaleriItem(galItem, status)
                        } + pendingDeleteGal
                        galeriDao.replaceAllGaleri(entitiesToInsert)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating galeri Room DB: ${e.message}")
                    }
                }
                response.aspirasi?.let { rawAsp ->
                    val cleanAsp = rawAsp.filter { it.nama.isNotBlank() || it.pesan.isNotBlank() }.map { item ->
                        val existing = existingAspById[item.id]
                        val hasRemoteReply = item.tanggapanPengurus.isNotBlank() ||
                            item.fotoPengerjaan.isNotBlank() ||
                            item.penanggapNama.isNotBlank()
                        item.copy(
                            noRumah = item.noRumah.ifBlank { existing?.noRumah.orEmpty() },
                            sembunyikanNama = item.sembunyikanNama || (existing?.sembunyikanNama == true),
                            fotoMasalah = AspirasiSheetColumns.splitPhotoSlots(
                                pickPreservedMultiPhoto(item.fotoMasalah, existing?.fotoMasalah)
                            ).joinToString(","),
                            fotoPengerjaan = AspirasiSheetColumns.splitPhotoSlots(
                                pickPreservedMultiPhoto(item.fotoPengerjaan, existing?.fotoPengerjaan)
                            ).joinToString(","),
                            penanggapNama = item.penanggapNama.ifBlank {
                                if (hasRemoteReply) existing?.penanggapNama.orEmpty() else ""
                            },
                            penanggapUsername = item.penanggapUsername.ifBlank {
                                if (hasRemoteReply) existing?.penanggapUsername.orEmpty() else ""
                            },
                            penanggapNamaAsli = item.penanggapNamaAsli.ifBlank {
                                if (hasRemoteReply) existing?.penanggapNamaAsli.orEmpty() else ""
                            },
                            penanggapPeran = item.penanggapPeran.ifBlank {
                                if (hasRemoteReply) existing?.penanggapPeran.orEmpty() else ""
                            },
                            waktuTanggapan = item.waktuTanggapan.ifBlank {
                                if (hasRemoteReply) existing?.waktuTanggapan.orEmpty() else ""
                            }
                        )
                    }
                    val pendingAsp = try {
                        aspirasiDao.getPendingSyncAspirasi()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val pendingDeleteAsp = pendingAsp.filter { it.syncStatus == AspirasiEntity.SYNC_STATUS_PENDING_DELETE }
                    val pendingDeleteAspIds = pendingDeleteAsp.map { it.id }.toSet()
                    val pendingUploadAsp = pendingAsp.filter { it.syncStatus == AspirasiEntity.SYNC_STATUS_PENDING_UPLOAD }
                    val stillPendingUploadMap = linkedMapOf<String, AspirasiEntity>()
                    val remoteAspById = cleanAsp.associateBy { it.id }

                    pendingUploadAsp.forEach { entity ->
                        val localItem = entity.toAspirasiItem()
                        val remoteItem = remoteAspById[localItem.id]
                        val hasLocalReply = localItem.tanggapanPengurus.isNotBlank() ||
                            localItem.fotoPengerjaan.isNotBlank() ||
                            localItem.penanggapNama.isNotBlank()
                        val hasRemoteReply = remoteItem != null && (
                            remoteItem.tanggapanPengurus.isNotBlank() ||
                                remoteItem.fotoPengerjaan.isNotBlank() ||
                                remoteItem.penanggapNama.isNotBlank()
                            )
                        val needsReplyRetry = hasLocalReply && (remoteItem == null || !hasRemoteReply)
                        val needsAddRetry = remoteItem == null && !hasLocalReply
                        // Jika Firebase tidak aktif dan balasan/aspirasi lokal belum masuk Sheet, coba kirim ulang saat sinkronisasi
                        val syncedToSheetNow = if (!syncManager.isFirebaseConfigured() && url.isNotBlank()) {
                            when {
                                needsReplyRetry -> {
                                    val json = buildAspirasiSheetPayload(
                                        item = localItem,
                                        useFallbackCodec = false
                                    )
                                    sheetsService.sendAction(url, "respond_aspirasi", "Aspirasi", getSheetSyncKey(), json, localItem.id)
                                }
                                needsAddRetry -> {
                                    val json = buildAspirasiSheetPayload(
                                        item = localItem,
                                        useFallbackCodec = false
                                    )
                                    sheetsService.sendAction(url, "add", "Aspirasi", "", json)
                                }
                                else -> false
                            }
                        } else false

                        if (syncedToSheetNow) {
                            stillPendingUploadMap[entity.id] = entity.copy(syncStatus = AspirasiEntity.SYNC_STATUS_SYNCED)
                        } else if (remoteItem != null && !needsReplyRetry) {
                            // Data sudah ada di Spreadsheet tanpa tanggapan lokal yang tertunda:
                            // Utamakan data terbaru dari Spreadsheet (termasuk perubahan Status Menunggu -> Selesai).
                        } else {
                            stillPendingUploadMap[entity.id] = entity
                        }
                    }

                    val remoteVisibleAsp = cleanAsp.filterNot { it.id in pendingDeleteAspIds }.map { remoteItem ->
                        stillPendingUploadMap[remoteItem.id]?.toAspirasiItem() ?: remoteItem
                    }
                    val remoteVisibleAspIds = remoteVisibleAsp.map { it.id }.toSet()
                    val extraPendingUploadAsp = stillPendingUploadMap.values.filter { it.id !in remoteVisibleAspIds }
                    val mergedAsp = extraPendingUploadAsp.map { it.toAspirasiItem() } + remoteVisibleAsp

                    _aspirasiList.value = mergedAsp
                    saveAspirasiToCache(mergedAsp)
                    try {
                        val entitiesToInsert = mergedAsp.map { aspItem ->
                            val status = stillPendingUploadMap[aspItem.id]?.syncStatus
                                ?: AspirasiEntity.SYNC_STATUS_SYNCED
                            AspirasiEntity.fromAspirasiItem(aspItem, status)
                        } + pendingDeleteAsp
                        aspirasiDao.replaceAllAspirasi(entitiesToInsert)
                    } catch (e: Exception) {
                        Log.e(TAG, "Error updating aspirasi Room DB: ${e.message}")
                    }
                }
                response.inventaris?.let { rawInv ->
                    val cleanInv = rawInv
                        .filter { it.keterangan.isNotBlank() || it.jumlah.isNotBlank() }
                        .mapIndexed { idx, item ->
                            val resolvedNo = if (item.no > 0) item.no else idx + 1
                            val resolvedRow = if (item.rowNumber >= 5) item.rowNumber else 5 + idx
                            item.copy(
                                no = resolvedNo,
                                keterangan = item.keterangan.trim(),
                                jumlah = item.jumlah.trim(),
                                rowNumber = resolvedRow
                            )
                        }
                        .sortedBy { it.no }
                    _inventarisList.value = cleanInv
                    saveInventarisToCache(cleanInv)
                }

                saveToCache()
                com.example.util.RemoteNotificationTracker.processRemoteUpdates(
                    context = context,
                    undanganList = if (response.undangan != null) _undanganList.value else emptyList(),
                    aspirasiList = if (response.aspirasi != null) _aspirasiList.value else emptyList()
                )
                lastSuccessfulSyncTimeMs = System.currentTimeMillis()
                syncHealthState = SyncHealthState(
                    isSyncing = false,
                    hasVerifiedScriptStatus = true,
                    lastSyncSucceeded = true,
                    scriptVersion = response.scriptVersion,
                    driveAuthorized = response.driveAuthorized,
                    hasUnreadableImageFormula = response.hasUnreadableImageFormula,
                    lastErrorMessage = null
                )
                applySyncHealthEvaluation()
                Result.success(Unit)
            } catch (e: Exception) {
                if (_inventarisList.value.isEmpty() && !GoogleSheetsService.isLocalTestUrl(url)) {
                    val fallbackInv = try {
                        sheetsService.fetchInventarisStandaloneFallback(url)
                    } catch (_: Exception) {
                        null
                    }
                    if (!fallbackInv.isNullOrEmpty()) {
                        val cleanInv = fallbackInv
                            .filter { it.keterangan.isNotBlank() || it.jumlah.isNotBlank() }
                            .mapIndexed { idx, item ->
                                val resolvedNo = if (item.no > 0) item.no else idx + 1
                                val resolvedRow = if (item.rowNumber >= 5) item.rowNumber else 5 + idx
                                item.copy(
                                    no = resolvedNo,
                                    keterangan = item.keterangan.trim(),
                                    jumlah = item.jumlah.trim(),
                                    rowNumber = resolvedRow
                                )
                            }
                            .sortedBy { it.no }
                        _inventarisList.value = cleanInv
                        saveInventarisToCache(cleanInv)
                    }
                }
                val rawErr = e.localizedMessage ?: "Cek koneksi internet/URL"
                syncHealthState = syncHealthState.copy(
                    isSyncing = false,
                    lastSyncSucceeded = false,
                    lastErrorMessage = rawErr
                )
                applySyncHealthEvaluation()
                Result.failure(e)
            } finally {
                _isSyncing.value = false
            }
        }
    }

    // --- KAS RT ACTIONS ---
    suspend fun addKas(item: KasItem): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            val isEdit = item.id.isNotBlank()
            val itemId = if (isEdit) item.id else "KAS-${System.currentTimeMillis()}"
            val initialPhoto = if (item.buktiFoto.isNotBlank()) {
                com.example.util.PhotoStorageHelper.ensurePersistentUri(context, item.buktiFoto)
            } else ""

            val resolvedPeriode = item.periodeBulan.trim().ifBlank {
                com.example.util.KasRecapHelper.resolvePeriodeKey("", item.tanggal)
            }
            val optimisticItem = item.copy(
                id = itemId,
                periodeBulan = resolvedPeriode,
                buktiFoto = initialPhoto
            )
            val baseList = _kasList.value.toMutableList()
            if (isEdit) {
                val idx = baseList.indexOfFirst { it.id == itemId }
                if (idx != -1) baseList[idx] = optimisticItem else baseList.add(optimisticItem)
            } else {
                baseList.add(optimisticItem)
            }
            _kasList.value = recalculateKasBalances(baseList)
            refreshKasRecapDerivedState()
            saveToCache()

            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.KAS_RT, itemId)
            val clientIdsObj = JSONObject()
            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val photoRequested = item.buktiFoto.isNotBlank()
            var anyPhotoNetworkError = photoRequested && !isOnline
            val cloudBuktiFoto = if (photoRequested) {
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, 0, initialPhoto)
                clientIdsObj.put("slot_0", clientPhotoId)
                val res = processPhotoForCloudSharing(initialPhoto, "kas_bukti", clientPhotoId)
                if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                    anyPhotoNetworkError = true
                }
                res
            } else ""
            val photoUploaded = !photoRequested || com.example.util.PhotoStorageHelper.isPublicHttpUrl(cloudBuktiFoto)

            val updatedList = _kasList.value.toMutableList()
            val targetIdx = updatedList.indexOfFirst { it.id == itemId }
            val currentItem = if (targetIdx != -1) updatedList[targetIdx] else optimisticItem
            val finalItem = currentItem.copy(buktiFoto = cloudBuktiFoto)
            if (targetIdx != -1) updatedList[targetIdx] = finalItem
            val recalculated = recalculateKasBalances(updatedList)
            _kasList.value = recalculated
            refreshKasRecapDerivedState()
            saveToCache()
            val savedItem = recalculated.firstOrNull { it.id == itemId } ?: finalItem

            syncManager.saveKas(savedItem)

            if (!isEdit) {
                val nominal = if (savedItem.masuk > 0L) savedItem.masuk else savedItem.keluar
                val jenis = if (savedItem.masuk > 0L) "Pemasukan (+)" else "Pengeluaran (-)"
                com.example.util.NotificationHelper.showPushNotification(
                    context = context,
                    title = "💰 Transaksi Kas RT $jenis",
                    message = "${savedItem.keterangan}: Rp $nominal",
                    channelId = com.example.util.NotificationHelper.CHANNEL_KAS,
                    type = "KAS"
                )
            }

            val kasAction = if (isEdit) "edit" else "add"
            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                val json = PendingUploadProcessor.kasToJson(savedItem, forSheet = true)
                sheetsService.sendAction(
                    url,
                    kasAction,
                    "Kas_RT",
                    getSheetSyncKey(),
                    json,
                    savedItem.id
                )
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!allPhotosOkOrNotRequested(photoRequested, photoUploaded) || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.KAS_RT,
                        itemId = savedItem.id,
                        action = kasAction,
                        payloadJson = PendingUploadProcessor.kasToJson(savedItem, forSheet = false).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && photoUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = photoUploaded,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = "Transaksi Kas",
                    photoRequested = photoRequested,
                    photoUploaded = photoUploaded,
                    sheetSynced = sheetOk,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun deleteKas(id: String): Boolean = withContext(Dispatchers.IO) {
        pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.KAS_RT, id))
        val updated = _kasList.value.filter { it.id != id }
        _kasList.value = recalculateKasBalances(updated)
        refreshKasRecapDerivedState()
        saveToCache()

        // Sync deletion to Room Local DB and Cloud Firestore
        syncManager.deleteKas(id)

        if (_sheetUrl.value.isNotBlank()) {
            sheetsService.sendAction(_sheetUrl.value, "delete", "Kas_RT", getSheetSyncKey(), JSONObject(), id)
        }
        true
    }

    private fun recalculateKasBalances(items: List<KasItem>): List<KasItem> {
        return com.example.util.KasRecapHelper.normalizeAndRecalculateKas(items)
    }

    private fun refreshKasRecapDerivedState(
        remoteRekap: List<KasMonthlyRecap>? = cachedRemoteRekapBulanan,
        remoteRolling12: List<KasMonthlyRecap>? = cachedRemoteRolling12,
        remoteSummary: KasSummaryTotals? = cachedRemoteSummary
    ) {
        val currentKas = _kasList.value
        val localRekap = com.example.util.KasRecapHelper.buildFullMonthlyRecap(currentKas)
        val mergedRekap = if (localRekap.isNotEmpty()) {
            val map = linkedMapOf<String, KasMonthlyRecap>()
            com.example.util.KasRecapHelper.normalizeRecapList(remoteRekap.orEmpty()).forEach { map[it.periodeBulan] = it }
            localRekap.forEach { map[it.periodeBulan] = it }
            com.example.util.KasRecapHelper.recomputeRunningSaldos(map.values.toList())
        } else {
            com.example.util.KasRecapHelper.normalizeRecapList(remoteRekap.orEmpty())
        }

        _rekapBulananList.value = mergedRekap
        _rolling12List.value = com.example.util.KasRecapHelper.buildRolling12(
            kasList = currentKas,
            remoteRekap = mergedRekap,
            remoteRolling12 = remoteRolling12
        )
        _kasSummaryTotals.value = com.example.util.KasRecapHelper.computeUnifiedSummary(
            kasList = currentKas,
            rekapBulanan = mergedRekap,
            remoteSummary = remoteSummary
        )
    }

    // --- PENGURUS ACTIONS ---
    suspend fun addOrUpdatePengurus(item: PengurusItem, isEdit: Boolean): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            val itemId = if (item.id.isBlank()) "PGR-${System.currentTimeMillis()}" else item.id
            val initialFoto = if (item.foto.isNotBlank()) {
                com.example.util.PhotoStorageHelper.ensurePersistentUri(context, item.foto)
            } else ""
            val optimisticItem = item.copy(id = itemId, foto = initialFoto)

            val baseList = _pengurusList.value.toMutableList()
            if (isEdit) {
                val index = baseList.indexOfFirst { it.id == itemId }
                if (index != -1) baseList[index] = optimisticItem else baseList.add(optimisticItem)
            } else {
                baseList.add(optimisticItem)
            }
            _pengurusList.value = baseList
            saveToCache()

            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.PENGURUS, itemId)
            val clientIdsObj = JSONObject()
            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val photoRequested = item.foto.isNotBlank()
            var anyPhotoNetworkError = photoRequested && !isOnline
            val processedFoto = if (photoRequested) {
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, 0, initialFoto)
                clientIdsObj.put("slot_0", clientPhotoId)
                val res = processPhotoForCloudSharing(initialFoto, "pengurus", clientPhotoId)
                if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                    anyPhotoNetworkError = true
                }
                res
            } else ""
            val photoUploaded = !photoRequested || com.example.util.PhotoStorageHelper.isPublicHttpUrl(processedFoto)

            val fullItem = optimisticItem.copy(foto = processedFoto)
            val updatedList = _pengurusList.value.toMutableList()
            val idx = updatedList.indexOfFirst { it.id == itemId }
            if (idx != -1) updatedList[idx] = fullItem
            _pengurusList.value = updatedList
            refreshActiveRoleDisplayName()
            saveToCache()

            val pgrAction = if (isEdit) "edit" else "add"
            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                val json = PendingUploadProcessor.pengurusToJson(fullItem, forSheet = true)
                sheetsService.sendAction(url, pgrAction, "Pengurus", getSheetSyncKey(), json, fullItem.id)
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!photoUploaded || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.PENGURUS,
                        itemId = fullItem.id,
                        action = pgrAction,
                        payloadJson = PendingUploadProcessor.pengurusToJson(fullItem, forSheet = false).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && photoUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = photoUploaded,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = "Data Pengurus RT",
                    photoRequested = photoRequested,
                    photoUploaded = photoUploaded,
                    sheetSynced = sheetOk,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun deletePengurus(id: String): Boolean = withContext(Dispatchers.IO) {
        pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.PENGURUS, id))
        _pengurusList.value = _pengurusList.value.filter { it.id != id }
        saveToCache()
        if (_sheetUrl.value.isNotBlank()) {
            sheetsService.sendAction(_sheetUrl.value, "delete", "Pengurus", getSheetSyncKey(), JSONObject(), id)
        }
        true
    }

    // --- UNDANGAN ACTIONS ---
    suspend fun addOrUpdateUndangan(item: UndanganItem, isEdit: Boolean): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            val rawBase = if (item.id.isBlank()) item.copy(id = "UND-${System.currentTimeMillis()}") else item
            val initialPhoto = if (rawBase.foto.isNotBlank()) {
                com.example.util.PhotoStorageHelper.ensurePersistentUri(context, rawBase.foto)
            } else ""
            val baseItem = rawBase.copy(foto = initialPhoto)
            val existing = _undanganList.value.firstOrNull { it.id == baseItem.id }
            // Pertahankan pengingat aktif jika sedang mengedit acara dan item input belum membawa metadata pengingat
            val optimisticItem = if (isEdit && existing != null && existing.isReminderActive && !baseItem.isReminderActive && !baseItem.isPengumuman) {
                val mergedKet = com.example.util.ReminderCodec.encodeIntoKeterangan(
                    baseItem.cleanKeterangan,
                    existing.effectiveReminderMenit,
                    existing.effectiveReminderTargetMillis,
                    existing.effectiveReminderActivatedMillis
                )
                baseItem.copy(
                    keterangan = mergedKet,
                    pengingatMenit = existing.effectiveReminderMenit,
                    pengingatAktif = true,
                    pengingatTargetMillis = existing.effectiveReminderTargetMillis,
                    pengingatActivatedMillis = existing.effectiveReminderActivatedMillis
                )
            } else {
                baseItem
            }

            val updated = _undanganList.value.toMutableList()
            if (isEdit) {
                val index = updated.indexOfFirst { it.id == optimisticItem.id }
                if (index != -1) updated[index] = optimisticItem else updated.add(optimisticItem)
            } else {
                updated.add(0, optimisticItem) // Most recent first
            }
            _undanganList.value = updated
            saveToCache()
            com.example.util.ReminderScheduler.syncAlarmsAndCheckDue(context, updated)

            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.UNDANGAN, optimisticItem.id)
            val clientIdsObj = JSONObject()
            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val photoRequested = item.foto.isNotBlank()
            var anyPhotoNetworkError = photoRequested && !isOnline
            val cloudPhoto = if (photoRequested) {
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, optimisticItem.id, 0, initialPhoto)
                clientIdsObj.put("slot_0", clientPhotoId)
                val res = processPhotoForCloudSharing(initialPhoto, "undangan_foto", clientPhotoId)
                if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                    anyPhotoNetworkError = true
                }
                res
            } else ""
            val photoUploaded = !photoRequested || com.example.util.PhotoStorageHelper.isPublicHttpUrl(cloudPhoto)
            val resolvedItem = optimisticItem.copy(foto = cloudPhoto)

            if (resolvedItem.foto != optimisticItem.foto) {
                val syncedList = _undanganList.value.toMutableList()
                val idx = syncedList.indexOfFirst { it.id == resolvedItem.id }
                if (idx != -1) syncedList[idx] = resolvedItem
                _undanganList.value = syncedList
                saveToCache()
            }
            com.example.util.RemoteNotificationTracker.markLocalUndanganHandled(context, resolvedItem)

            val undAction = if (isEdit) "edit" else "add"
            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                val json = buildUndanganJson(resolvedItem, forSheet = true)
                sheetsService.sendAction(url, undAction, "Undangan", getSheetSyncKey(), json, resolvedItem.id)
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!photoUploaded || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.UNDANGAN,
                        itemId = resolvedItem.id,
                        action = undAction,
                        payloadJson = PendingUploadProcessor.undanganToJson(resolvedItem, forSheet = false).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && photoUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            val entityLabel = if (resolvedItem.isPengumuman) "Pengumuman" else "Undangan"
            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = photoUploaded,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = entityLabel,
                    photoRequested = photoRequested,
                    photoUploaded = photoUploaded,
                    sheetSynced = sheetOk,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun deleteUndangan(id: String): Boolean = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.UNDANGAN, id))
            com.example.util.ReminderScheduler.cancelReminderAlarm(context, id)
            _undanganList.value = _undanganList.value.filter { it.id != id }
            saveToCache()
            if (_sheetUrl.value.isNotBlank()) {
                sheetsService.sendAction(_sheetUrl.value, "delete", "Undangan", getSheetSyncKey(), JSONObject(), id)
            }
            true
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun activateEventReminder(
        undangan: UndanganItem,
        minutes: Int,
        mode: ReminderMode
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            if (undangan.isPengumuman) {
                return@withContext Pair(false, "Pengingat hanya untuk acara terjadwal (Rapat / Gotong Royong).")
            }
            val nowMillis = System.currentTimeMillis()
            val eventStartMillis = com.example.util.ReminderCalculator.parseEventStartMillis(undangan.tanggal, undangan.waktu)
            val targetMillis = com.example.util.ReminderCalculator.calculateTargetMillis(
                mode = mode,
                minutes = minutes,
                eventStartMillis = eventStartMillis,
                nowMillis = nowMillis
            ) ?: return@withContext Pair(false, "Format tanggal/waktu acara belum mendukung mode sebelum acara. Gunakan mode 'Dalam X Menit'.")

            if (mode == ReminderMode.BEFORE_EVENT && targetMillis <= nowMillis) {
                return@withContext Pair(false, "Waktu pengingat (${minutes} menit sebelum acara) sudah terlewat. Pilih menit lebih kecil atau mode 'Dalam X Menit'.")
            }

            val encodedKet = com.example.util.ReminderCodec.encodeIntoKeterangan(
                rawKeterangan = undangan.cleanKeterangan,
                minutes = minutes,
                targetMillis = targetMillis,
                activatedMillis = nowMillis
            )
            val updatedItem = undangan.copy(
                keterangan = encodedKet,
                pengingatMenit = minutes,
                pengingatAktif = true,
                pengingatTargetMillis = targetMillis,
                pengingatActivatedMillis = nowMillis
            )

            val list = _undanganList.value.toMutableList()
            val idx = list.indexOfFirst { it.id == updatedItem.id }
            if (idx != -1) list[idx] = updatedItem else list.add(0, updatedItem)
            _undanganList.value = list
            saveToCache()

            com.example.util.RemoteNotificationTracker.markLocalUndanganHandled(context, updatedItem)
            com.example.util.ReminderScheduler.syncAlarmsAndCheckDue(context, list)

            val sheetOk = if (_sheetUrl.value.isNotBlank()) {
                sheetsService.sendAction(
                    _sheetUrl.value,
                    "edit",
                    "Undangan",
                    getSheetSyncKey(),
                    buildUndanganJson(updatedItem, forSheet = true),
                    updatedItem.id
                )
            } else false

            val clockStr = com.example.util.ReminderCalculator.formatClockTime(targetMillis)
            val msg = if (sheetOk) {
                "Pengingat '${updatedItem.cleanJudul}' diaktifkan (${minutes} menit, aktif pada $clockStr) & dikirim ke HP warga!"
            } else {
                "Pengingat '${updatedItem.cleanJudul}' tersimpan di HP ini (${minutes} menit), namun gagal sinkron ke Spreadsheet."
            }
            Pair(true, msg)
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun cancelEventReminder(undangan: UndanganItem): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            com.example.util.ReminderScheduler.cancelReminderAlarm(context, undangan.id)
            val updatedItem = undangan.copy(
                keterangan = undangan.cleanKeterangan,
                pengingatMenit = 0,
                pengingatAktif = false,
                pengingatTargetMillis = 0L,
                pengingatActivatedMillis = 0L
            )

            val list = _undanganList.value.toMutableList()
            val idx = list.indexOfFirst { it.id == updatedItem.id }
            if (idx != -1) list[idx] = updatedItem
            _undanganList.value = list
            saveToCache()

            val sheetOk = if (_sheetUrl.value.isNotBlank()) {
                sheetsService.sendAction(
                    _sheetUrl.value,
                    "edit",
                    "Undangan",
                    getSheetSyncKey(),
                    buildUndanganJson(updatedItem, forSheet = true),
                    updatedItem.id
                )
            } else false

            val msg = if (sheetOk) {
                "Pengingat '${updatedItem.cleanJudul}' dinonaktifkan untuk seluruh warga."
            } else {
                "Pengingat '${updatedItem.cleanJudul}' dinonaktifkan secara lokal."
            }
            Pair(true, msg)
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    private fun buildUndanganJson(item: UndanganItem, forSheet: Boolean = false): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("judul", item.judul)
        put("tanggal", item.tanggal)
        put("waktu", item.waktu)
        put("lokasi", item.lokasi)
        put("keterangan", item.keterangan)
        put("tipe", item.tipe)
        put("pengingatMenit", item.effectiveReminderMenit)
        put("pengingatAktif", item.isReminderActive)
        put("pengingatTargetMillis", item.effectiveReminderTargetMillis)
        put("pengingatActivatedMillis", item.effectiveReminderActivatedMillis)
        put("foto", if (forSheet) toSheetImageFormula(item.foto) else item.foto)
    }

    private fun toSheetImageFormula(urlOrUri: String): String {
        return com.example.util.PhotoStorageHelper.formatAsImageFormula(urlOrUri)
    }

    private fun allPhotosOkOrNotRequested(photoRequested: Boolean, photoUploaded: Boolean): Boolean {
        return !photoRequested || photoUploaded
    }

    private fun buildSaveStatusMessage(
        entityName: String,
        photoRequested: Boolean,
        photoUploaded: Boolean,
        sheetSynced: Boolean,
        firestoreSynced: Boolean = false,
        queuedForRetry: Boolean = false
    ): String {
        if (queuedForRetry) {
            return if (photoRequested && !photoUploaded) {
                "$entityName & foto tersimpan di HP. Menunggu jaringan / dalam antrean kirim ulang."
            } else {
                "$entityName tersimpan di HP. Menunggu jaringan / dalam antrean kirim ulang."
            }
        }
        val isAdmin = _userRole.value == UserRole.ADMIN_UTAMA
        val driveErr = sheetsService.lastDriveUploadError?.takeIf { it.isNotBlank() }
        val actionErr = sheetsService.lastActionError?.takeIf { it.isNotBlank() }
        val driveSuffix = if (driveErr != null && isAdmin) " ($driveErr)" else ""
        val sheetErrSuffix = if (actionErr != null && isAdmin) " ($actionErr)" else ""
        return when {
            photoRequested && photoUploaded && sheetSynced ->
                if (isAdmin) {
                    "$entityName & foto berhasil diunggah ke Cloud dan dicatat ke Spreadsheet (=IMAGE)."
                } else {
                    "$entityName & foto berhasil disimpan dan tersinkron!"
                }
            !photoRequested && sheetSynced ->
                if (isAdmin) {
                    "$entityName berhasil disimpan & dicatat ke Spreadsheet!"
                } else {
                    "$entityName berhasil disimpan dan tersinkron!"
                }
            photoRequested && !photoUploaded && sheetSynced ->
                if (isAdmin) {
                    "$entityName masuk ke Spreadsheet, namun foto gagal diunggah ke Google Drive/Cloud$driveSuffix."
                } else {
                    "$entityName berhasil disimpan, namun sebagian foto masih menunggu koneksi untuk diunggah."
                }
            photoRequested && photoUploaded && !sheetSynced ->
                when {
                    firestoreSynced ->
                        if (isAdmin) {
                            "Foto & $entityName tersimpan ke Cloud Firestore, namun gagal dicatat ke Spreadsheet$sheetErrSuffix."
                        } else {
                            "Foto & $entityName berhasil tersimpan!"
                        }
                    !isAdmin ->
                        "Foto berhasil diunggah, namun $entityName belum terkirim ke server RT. Periksa koneksi internet Anda."
                    else ->
                        "Foto berhasil diunggah ke Cloud, namun $entityName gagal dicatat ke Spreadsheet$sheetErrSuffix."
                }
            else ->
                when {
                    firestoreSynced ->
                        if (isAdmin) {
                            "$entityName tersimpan ke Cloud Firestore, namun gagal dicatat ke Spreadsheet$sheetErrSuffix."
                        } else {
                            "$entityName berhasil tersimpan!"
                        }
                    !isAdmin ->
                        "$entityName tersimpan di HP, akan dikirim ulang saat koneksi internet tersedia."
                    else ->
                        "$entityName tersimpan di HP, namun gagal dikirim ke Spreadsheet$sheetErrSuffix. Periksa koneksi internet / URL Apps Script."
                }
        }
    }

    /**
     * Mengunggah foto lokal HP (file:// atau content://) ke Cloud Storage / Google Drive
     * terlebih dahulu sebelum disimpan ke Google Sheets agar mendapatkan URL publik permanen.
     * Gambar dikompresi otomatis (maks 1200px, JPEG 78) sebelum dikonversi ke Base64.
     */
    private suspend fun processPhotoForCloudSharing(
        rawUri: String,
        filenamePrefix: String,
        clientPhotoId: String? = null
    ): String {
        val clean = com.example.util.PhotoStorageHelper.extractUrlFromFormula(rawUri)
        if (clean.isBlank()) return ""
        if (clean.startsWith("http://") || clean.startsWith("https://")) {
            return clean
        }

        // Simpan salinan lokal permanen terlebih dahulu agar stream foto aman dibaca
        val persistentUri = com.example.util.PhotoStorageHelper.ensurePersistentUri(context, clean)
        val currentUrl = _sheetUrl.value
        val isOnline = GoogleSheetsService.isLocalTestUrl(currentUrl) || GoogleSheetsService.isDeviceOnline(context)
        if (!isOnline) {
            return persistentUri
        }

        val seq = photoUploadSeq.incrementAndGet()
        val filename = "${filenamePrefix}_${System.currentTimeMillis()}_$seq.jpg"

        // Kompresi otomatis satu kali (lebar maksimal 1200px, kualitas JPEG 78, batas payload 450KB)
        val compressedBytes = com.example.util.PhotoStorageHelper.compressAndGetImageBytes(
            context = context,
            uriOrPath = persistentUri,
            maxDimension = com.example.util.PhotoStorageHelper.UPLOAD_MAX_WIDTH,
            quality = com.example.util.PhotoStorageHelper.UPLOAD_JPEG_QUALITY,
            maxBytes = com.example.util.PhotoStorageHelper.UPLOAD_MAX_PAYLOAD_BYTES
        ) ?: return persistentUri
        if (compressedBytes.isEmpty()) return persistentUri

        // 1. Prioritas Utama: Unggah ke Google Drive melalui Google Apps Script Web App
        val base64Data = "data:image/jpeg;base64," +
            android.util.Base64.encodeToString(compressedBytes, android.util.Base64.NO_WRAP)
        if (currentUrl.isNotBlank() && base64Data.isNotBlank()) {
            val driveUrl = sheetsService.uploadPhotoToDrive(
                url = currentUrl,
                password = getSheetSyncKey(),
                base64Data = base64Data,
                filename = filename,
                clientPhotoId = clientPhotoId
            )
            if (!driveUrl.isNullOrBlank()) {
                return driveUrl
            }
        }

        // 2. Prioritas Kedua: Unggah ke Cloud Storage publik hanya jika online & error bukan gangguan jaringan
        if (!sheetsService.lastDriveUploadWasNetworkError &&
            (GoogleSheetsService.isLocalTestUrl(currentUrl) || GoogleSheetsService.isDeviceOnline(context))
        ) {
            val publicCloudUrl = sheetsService.uploadPhotoToPublicCloud(compressedBytes, filename)
            if (!publicCloudUrl.isNullOrBlank()) {
                return publicCloudUrl
            }
        }

        // Jika offline/gagal jaringan, simpan lokal di perangkat untuk dikirim ulang otomatis via antrean
        return persistentUri
    }

    // --- GALERI ACTIONS ---
    suspend fun addGaleri(item: GaleriItem): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            val isEdit = item.id.isNotBlank()
            val rawId = if (!isEdit) "GAL-${System.currentTimeMillis()}" else item.id
            val itemId = com.example.util.GaleriMultiPhotoHelper.baseGaleriId(rawId)
            val cleanJudul = com.example.util.GaleriMultiPhotoHelper.stripPhotoSuffix(item.judul)

            val existingEntry = if (isEdit) {
                _galeriList.value.firstOrNull { it.id == itemId || it.id == rawId }
                    ?: runCatching { galeriDao.getAllGaleriList().firstOrNull { it.id == itemId }?.toGaleriItem() }.getOrNull()
            } else {
                null
            }
            val existingTanggal = existingEntry?.tanggal?.trim().orEmpty()
            val incomingTanggal = item.tanggal.trim()
            val existingIso = com.example.util.IndonesianDateHelper.toIsoDate(existingTanggal)
            val incomingIso = com.example.util.IndonesianDateHelper.toIsoDate(incomingTanggal)
            val tanggalPreserved = isEdit && existingTanggal.isNotBlank() && (
                incomingTanggal.isBlank() ||
                    incomingTanggal == existingTanggal ||
                    (existingIso.isNotBlank() && incomingIso == existingIso)
                )
            val resolvedTanggal = if (tanggalPreserved) existingTanggal else incomingTanggal

            val resolvedPetugas = item.petugas.trim()
                .ifBlank { existingEntry?.petugas?.trim().orEmpty() }
                .ifBlank {
                    _activeRoleDisplayName.value.takeIf { it.isNotBlank() && it != "Warga" } ?: "Seksi Dokumentasi"
                }
            localUnsyncedGaleriIds.add(itemId)

            val limitResult = com.example.util.GaleriMultiPhotoHelper.enforceMaxPhotos(
                item.foto.split(","),
                GaleriSheetColumns.MAX_PHOTO_SLOTS
            )
            val rawPhotos = limitResult.photos
            val persistentPhotos = rawPhotos.map {
                com.example.util.PhotoStorageHelper.ensurePersistentUri(context, it)
            }.filter { GaleriSheetColumns.isValidPhotoValue(it) }
                .take(GaleriSheetColumns.MAX_PHOTO_SLOTS)

            // Optimistic local update so user immediately sees their new/updated card & photo preview
            val optimisticItem = item.copy(
                id = itemId,
                tanggal = resolvedTanggal,
                judul = cleanJudul,
                kategori = item.kategori.ifBlank { existingEntry?.kategori?.ifBlank { "Dokumentasi" } ?: "Dokumentasi" },
                foto = persistentPhotos.joinToString(","),
                petugas = resolvedPetugas
            )
            val baseList = _galeriList.value.toMutableList()
            val existingIdx = baseList.indexOfFirst { it.id == itemId }
            if (isEdit && existingIdx != -1) {
                baseList[existingIdx] = optimisticItem
            } else {
                baseList.removeAll { it.id == itemId }
                baseList.add(0, optimisticItem)
            }
            _galeriList.value = baseList
            saveToCache()

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.GALERI, itemId)
            val clientIdsObj = JSONObject()
            var anyPhotoNetworkError = persistentPhotos.any { !com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) } && !isOnline

            // Upload all new local photos sequentially to Cloud (existing https URLs are preserved directly)
            val processedPhotos = mutableListOf<String>()
            persistentPhotos.forEachIndexed { index, uri ->
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, index, uri)
                clientIdsObj.put("slot_$index", clientPhotoId)
                if (index > 0 && com.example.util.PhotoStorageHelper.isLocalUri(uri) && isOnline && !anyPhotoNetworkError) {
                    delay(120)
                }
                val uploaded = if (anyPhotoNetworkError && com.example.util.PhotoStorageHelper.isLocalUri(uri)) {
                    uri
                } else {
                    val res = processPhotoForCloudSharing(uri, "galeri", clientPhotoId)
                    if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                        anyPhotoNetworkError = true
                    }
                    res
                }
                if (GaleriSheetColumns.isValidPhotoValue(uploaded)) {
                    processedPhotos.add(uploaded)
                }
            }
            val limitedProcessed = processedPhotos.distinct().take(GaleriSheetColumns.MAX_PHOTO_SLOTS)
            val finalFotoString = limitedProcessed.joinToString(",")
            val photoRequested = persistentPhotos.isNotEmpty()
            val allPhotosUploaded = !photoRequested || (
                limitedProcessed.size == persistentPhotos.size &&
                    limitedProcessed.all { com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) }
                )

            val fullItem = optimisticItem.copy(foto = finalFotoString)
            val updatedList = _galeriList.value.toMutableList()
            val idx = updatedList.indexOfFirst { it.id == itemId }
            if (idx != -1) updatedList[idx] = fullItem else updatedList.add(0, fullItem)
            _galeriList.value = updatedList
            saveToCache()

            val firestoreSynced = syncManager.saveGaleri(fullItem)

            val sheetAction = if (isEdit) "edit" else "add"
            val previousRowIds = if (isEdit) knownGaleriSheetRowIds[itemId].orEmpty() else emptyList()

            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                // Selalu kirim 1 baris tetap A..P (ID, Tanggal, Judul, Kategori, Keterangan, Foto_1..Foto_10, Petugas)
                // Slot kosong setelah jumlah foto (< 10) dibiarkan "" tanpa menggeser Petugas dan tanpa membuat baris baru.
                val fixedSheetSlots = com.example.util.GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                    limitedProcessed,
                    forSheet = true,
                    maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
                )
                val json = com.example.util.GaleriMultiPhotoHelper.buildCombinedRowPayload(
                    item = fullItem,
                    sheetFormulas = fixedSheetSlots,
                    originalTanggal = existingTanggal.ifBlank { resolvedTanggal },
                    preserveTanggal = tanggalPreserved,
                    appendPhotos = false
                )
                val sent = sheetsService.sendAction(
                    url,
                    sheetAction,
                    "Galeri",
                    getSheetSyncKey(),
                    json,
                    itemId
                )
                if (sent) {
                    knownGaleriSheetRowIds[itemId] = listOf(itemId)
                    knownGaleriSheetPhotos[itemId] = limitedProcessed.joinToString(",")
                    if (allPhotosUploaded) {
                        localUnsyncedGaleriIds.remove(itemId)
                    }
                    if (isEdit) {
                        previousRowIds.filter { it != itemId }.forEach { obsoleteId ->
                            sheetsService.sendAction(url, "delete", "Galeri", getSheetSyncKey(), JSONObject(), obsoleteId)
                        }
                    }
                }
                sent
            } else false

            if (sheetOk && allPhotosUploaded && !syncManager.isFirebaseConfigured()) {
                syncManager.markGaleriSynced(fullItem)
            }

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!allPhotosUploaded || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.GALERI,
                        itemId = itemId,
                        action = sheetAction,
                        payloadJson = PendingUploadProcessor.galeriToJson(
                            item = fullItem,
                            originalTanggal = existingTanggal.ifBlank { resolvedTanggal },
                            preserveTanggal = tanggalPreserved,
                            appendPhotos = false
                        ).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && allPhotosUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            val baseStatusMessage = buildSaveStatusMessage(
                entityName = if (isEdit) "Perubahan Galeri (${limitedProcessed.size} foto)" else "Dokumentasi Galeri (${limitedProcessed.size} foto)",
                photoRequested = photoRequested,
                photoUploaded = allPhotosUploaded,
                sheetSynced = sheetOk,
                firestoreSynced = firestoreSynced,
                queuedForRetry = shouldQueue
            )
            val finalMessage = if (limitResult.wasTrimmed && !limitResult.noticeMessage.isNullOrBlank()) {
                "${limitResult.noticeMessage} $baseStatusMessage"
            } else {
                baseStatusMessage
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = allPhotosUploaded,
                sheetSynced = sheetOk,
                message = finalMessage,
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    /**
     * Menambahkan foto susulan ke entri Galeri yang sudah ada pada baris & tanggal yang sama,
     * mengisi slot kosong berikutnya (Foto_1..Foto_10) tanpa menggeser/menghapus foto lama atau Petugas.
     */
    suspend fun addGaleriFollowUpPhotos(
        galeriId: String,
        followUpPhotosRaw: List<String>,
        petugasOverride: String? = null
    ): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        try {
            val itemId = com.example.util.GaleriMultiPhotoHelper.baseGaleriId(galeriId)
            val existingEntry = _galeriList.value.firstOrNull { it.id == itemId || it.id == galeriId }
                ?: runCatching { galeriDao.getAllGaleriList().firstOrNull { it.id == itemId }?.toGaleriItem() }.getOrNull()
                ?: return@withContext CloudSaveResult(
                    localSaved = false,
                    photoRequested = false,
                    photoUploadedToCloud = false,
                    sheetSynced = false,
                    message = "Data galeri tidak ditemukan untuk penambahan foto susulan."
                )

            val persistentNewPhotos = followUpPhotosRaw
                .flatMap { it.split(",") }
                .map { it.trim() }
                .filter { GaleriSheetColumns.isValidPhotoValue(it) }
                .map { com.example.util.PhotoStorageHelper.ensurePersistentUri(context, it) }
                .filter { GaleriSheetColumns.isValidPhotoValue(it) }
                .distinct()

            val optimisticMerge = com.example.util.GaleriMultiPhotoHelper.mergeFollowUpPhotoSlots(
                existingSlotsRaw = existingEntry.fotoSlots,
                followUpPhotosRaw = persistentNewPhotos,
                forSheet = false,
                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
            )
            val resolvedPetugas = petugasOverride?.trim().orEmpty()
                .ifBlank { existingEntry.petugas.trim() }
                .ifBlank {
                    _activeRoleDisplayName.value.takeIf { it.isNotBlank() && it != "Warga" } ?: "Seksi Dokumentasi"
                }

            localUnsyncedGaleriIds.add(itemId)
            val optimisticItem = existingEntry.copy(
                id = itemId,
                foto = optimisticMerge.mergedPhotos.joinToString(","),
                petugas = resolvedPetugas
            )
            val baseList = _galeriList.value.toMutableList()
            val existingIdx = baseList.indexOfFirst { it.id == itemId }
            if (existingIdx != -1) baseList[existingIdx] = optimisticItem else baseList.add(0, optimisticItem)
            _galeriList.value = baseList
            saveToCache()

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.GALERI, itemId)
            val clientIdsObj = JSONObject()

            // Unggah hanya foto susulan baru yang masih ber-URI lokal; foto lama di slot awal tetap utuh
            val existingSet = existingEntry.fotoSlots.toSet()
            val newlyAddedOnly = optimisticMerge.mergedPhotos.filter { it !in existingSet }
            var anyPhotoNetworkError = newlyAddedOnly.any { !com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) } && !isOnline
            val processedNewPhotos = mutableListOf<String>()
            val baseSlotOffset = existingEntry.fotoSlots.size
            newlyAddedOnly.forEachIndexed { idx, uri ->
                val slotIndex = baseSlotOffset + idx
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, slotIndex, uri)
                clientIdsObj.put("slot_$slotIndex", clientPhotoId)
                if (idx > 0 && com.example.util.PhotoStorageHelper.isLocalUri(uri) && isOnline && !anyPhotoNetworkError) {
                    delay(120)
                }
                val uploaded = if (anyPhotoNetworkError && com.example.util.PhotoStorageHelper.isLocalUri(uri)) {
                    uri
                } else {
                    val res = processPhotoForCloudSharing(uri, "galeri", clientPhotoId)
                    if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                        anyPhotoNetworkError = true
                    }
                    res
                }
                if (GaleriSheetColumns.isValidPhotoValue(uploaded)) {
                    processedNewPhotos.add(uploaded)
                }
            }

            val finalMerge = com.example.util.GaleriMultiPhotoHelper.mergeFollowUpPhotoSlots(
                existingSlotsRaw = existingEntry.fotoSlots,
                followUpPhotosRaw = processedNewPhotos,
                forSheet = false,
                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
            )
            val finalPhotos = finalMerge.mergedPhotos
            val photoRequested = newlyAddedOnly.isNotEmpty() || existingEntry.fotoSlots.isNotEmpty()
            val allPhotosUploaded = !photoRequested || finalPhotos.all {
                com.example.util.PhotoStorageHelper.isPublicHttpUrl(it)
            }

            val fullItem = optimisticItem.copy(foto = finalPhotos.joinToString(","))
            val updatedList = _galeriList.value.toMutableList()
            val idx = updatedList.indexOfFirst { it.id == itemId }
            if (idx != -1) updatedList[idx] = fullItem else updatedList.add(0, fullItem)
            _galeriList.value = updatedList
            saveToCache()

            val firestoreSynced = syncManager.saveGaleri(fullItem)

            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                val fixedSheetSlots = com.example.util.GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                    finalPhotos,
                    forSheet = true,
                    maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
                )
                val json = com.example.util.GaleriMultiPhotoHelper.buildCombinedRowPayload(
                    item = fullItem,
                    sheetFormulas = fixedSheetSlots,
                    originalTanggal = existingEntry.tanggal,
                    preserveTanggal = true,
                    appendPhotos = true
                )
                val sent = sheetsService.sendAction(
                    url,
                    "edit",
                    "Galeri",
                    getSheetSyncKey(),
                    json,
                    itemId
                )
                if (sent) {
                    knownGaleriSheetRowIds[itemId] = listOf(itemId)
                    knownGaleriSheetPhotos[itemId] = finalPhotos.joinToString(",")
                    if (allPhotosUploaded) {
                        localUnsyncedGaleriIds.remove(itemId)
                    }
                }
                sent
            } else false

            if (sheetOk && allPhotosUploaded && !syncManager.isFirebaseConfigured()) {
                syncManager.markGaleriSynced(fullItem)
            }

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!allPhotosUploaded || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.GALERI,
                        itemId = itemId,
                        action = "edit",
                        payloadJson = PendingUploadProcessor.galeriToJson(
                            item = fullItem,
                            originalTanggal = existingEntry.tanggal,
                            preserveTanggal = true,
                            appendPhotos = true
                        ).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && allPhotosUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            val baseStatusMessage = buildSaveStatusMessage(
                entityName = "Foto Susulan Galeri (${finalPhotos.size}/${GaleriSheetColumns.MAX_PHOTO_SLOTS} foto)",
                photoRequested = photoRequested,
                photoUploaded = allPhotosUploaded,
                sheetSynced = sheetOk,
                firestoreSynced = firestoreSynced,
                queuedForRetry = shouldQueue
            )
            val finalMessage = if (optimisticMerge.wasTrimmed && !optimisticMerge.noticeMessage.isNullOrBlank()) {
                "${optimisticMerge.noticeMessage} $baseStatusMessage"
            } else {
                baseStatusMessage
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = allPhotosUploaded,
                sheetSynced = sheetOk,
                message = finalMessage,
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    suspend fun deleteGaleri(id: String): Boolean = withContext(Dispatchers.IO) {
        val baseId = com.example.util.GaleriMultiPhotoHelper.baseGaleriId(id)
        pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.GALERI, baseId))
        val existingItem = _galeriList.value.firstOrNull { it.id == baseId || it.id == id }
        val photoCount = existingItem?.foto?.split(",")?.count { it.isNotBlank() }?.coerceIn(1, 10) ?: 10

        localUnsyncedGaleriIds.remove(baseId)
        localUnsyncedGaleriIds.remove(id)
        _galeriList.value = _galeriList.value.filter {
            it.id != baseId && it.id != id && com.example.util.GaleriMultiPhotoHelper.baseGaleriId(it.id) != baseId
        }
        saveToCache()
        syncManager.deleteGaleri(baseId)
        if (id != baseId) {
            syncManager.deleteGaleri(id)
        }

        if (_sheetUrl.value.isNotBlank()) {
            val recordedRowIds = knownGaleriSheetRowIds.remove(baseId).orEmpty()
            val candidateIds = com.example.util.GaleriMultiPhotoHelper.candidateRowIdsForDeletion(baseId, photoCount)
            val rowIdsToDelete = (recordedRowIds + candidateIds + listOf(id)).distinct()
            rowIdsToDelete.forEachIndexed { idx, rowId ->
                knownGaleriSheetPhotos.remove(rowId)
                if (idx > 0) delay(80)
                sheetsService.sendAction(_sheetUrl.value, "delete", "Galeri", getSheetSyncKey(), JSONObject(), rowId)
            }
        }
        true
    }

    internal fun buildAspirasiSheetPayload(
        item: AspirasiItem,
        useFallbackCodec: Boolean = false
    ): JSONObject {
        return PendingUploadProcessor.buildAspirasiSheetPayload(item, useFallbackCodec)
    }

    // --- ASPIRASI ACTIONS ---
    suspend fun submitAspirasiWarga(item: AspirasiItem): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        val saveResult = try {
            val itemId = if (item.id.isBlank()) "ASP-${System.currentTimeMillis()}" else item.id
            val rawMasalahPhotos = item.fotoMasalah.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct().take(5)
            val persistentPhotos = rawMasalahPhotos.map {
                com.example.util.PhotoStorageHelper.ensurePersistentUri(context, it)
            }.filter { it.isNotBlank() }
            val optimisticItem = item.copy(
                id = itemId,
                fotoMasalah = persistentPhotos.joinToString(","),
                status = "Menunggu"
            )

            val baseList = _aspirasiList.value.toMutableList()
            baseList.removeAll { it.id == itemId }
            baseList.add(0, optimisticItem)
            _aspirasiList.value = baseList
            saveToCache()

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.ASPIRASI_ADD, itemId)
            val clientIdsObj = JSONObject()
            val photoRequested = persistentPhotos.isNotEmpty()
            var anyPhotoNetworkError = persistentPhotos.any { !com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) } && !isOnline

            val processedPhotos = mutableListOf<String>()
            persistentPhotos.forEachIndexed { index, uri ->
                val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, index, uri)
                clientIdsObj.put("slot_$index", clientPhotoId)
                if (index > 0 && isOnline && !anyPhotoNetworkError) delay(120)
                val uploaded = if (anyPhotoNetworkError && com.example.util.PhotoStorageHelper.isLocalUri(uri)) {
                    uri
                } else {
                    val res = processPhotoForCloudSharing(uri, "aspirasi_masalah", clientPhotoId)
                    if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                        anyPhotoNetworkError = true
                    }
                    res
                }
                if (uploaded.isNotBlank()) processedPhotos.add(uploaded)
            }
            val finalFotoString = processedPhotos.joinToString(",")
            val photoUploaded = !photoRequested || (
                processedPhotos.size == persistentPhotos.size &&
                    processedPhotos.all { com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) }
                )

            val fullItem = optimisticItem.copy(fotoMasalah = finalFotoString)
            val updated = _aspirasiList.value.toMutableList()
            val idx = updated.indexOfFirst { it.id == itemId }
            if (idx != -1) updated[idx] = fullItem else updated.add(0, fullItem)
            _aspirasiList.value = updated
            saveToCache()

            val firestoreSynced = syncManager.saveAspirasi(fullItem)
            com.example.util.RemoteNotificationTracker.markLocalAspirasiSubmitted(context, fullItem)

            val notifSender = if (fullItem.sembunyikanNama) "Warga RT 005" else fullItem.nama
            com.example.util.NotificationHelper.showPushNotification(
                context = context,
                title = "🚨 Aspirasi Baru dari Warga!",
                message = "$notifSender (${fullItem.kategori}): ${fullItem.pesan}",
                channelId = com.example.util.NotificationHelper.CHANNEL_ASPIRASI,
                type = "ASPIRASI"
            )

            val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                val json = buildAspirasiSheetPayload(fullItem, useFallbackCodec = false)
                sheetsService.sendAction(url, "add", "Aspirasi", "", json, itemId)
            } else false

            if (sheetOk && !syncManager.isFirebaseConfigured()) {
                syncManager.markAspirasiSynced(fullItem)
            }

            val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && (!photoUploaded || !sheetOk) && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.ASPIRASI_ADD,
                        itemId = itemId,
                        action = "add",
                        payloadJson = PendingUploadProcessor.aspirasiToJson(fullItem).toString(),
                        photoClientIdsJson = clientIdsObj.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk && photoUploaded) {
                pendingUploadQueue.remove(taskKey)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = photoRequested,
                photoUploadedToCloud = photoUploaded,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = if (processedPhotos.size > 1) "Aspirasi Warga (${processedPhotos.size} foto)" else "Aspirasi Warga",
                    photoRequested = photoRequested,
                    photoUploaded = photoUploaded,
                    sheetSynced = sheetOk,
                    firestoreSynced = firestoreSynced,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
        if (saveResult.sheetSynced && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        saveResult
    }

    suspend fun respondAspirasi(
        id: String,
        status: String,
        tanggapan: String,
        fotoPengerjaan: String,
        namaPenanggap: String
    ): CloudSaveResult = withContext(Dispatchers.IO) {
        activeMutationCount.incrementAndGet()
        val saveResult = try {
            val baseList = _aspirasiList.value.toMutableList()
            val index = baseList.indexOfFirst { it.id == id }
            if (index != -1) {
                val current = baseList[index]
                val cleanTanggapan = com.example.util.AspirasiReplyCodec.stripMarker(tanggapan).trim()
                val cleanNamaPenanggap = namaPenanggap.trim()
                val activeAccount = _currentPengurusAccount.value
                val resolvedUsername = when (_userRole.value) {
                    UserRole.ADMIN_UTAMA -> ADMIN_UTAMA_USERNAME
                    UserRole.PENGURUS -> activeAccount?.username?.trim().orEmpty()
                    UserRole.WARGA -> ""
                }
                val resolvedNamaAsli = when (_userRole.value) {
                    UserRole.ADMIN_UTAMA -> resolveAdminDisplayName(_pengurusList.value)
                    UserRole.PENGURUS -> activeAccount?.namaAsli?.trim().orEmpty().ifBlank { resolvedUsername }
                    UserRole.WARGA -> ""
                }
                val resolvedPeran = when (_userRole.value) {
                    UserRole.ADMIN_UTAMA -> "Admin"
                    UserRole.PENGURUS -> "Pengurus"
                    UserRole.WARGA -> current.penanggapPeran
                }
                val resolvedWaktuTanggapan = com.example.util.IndonesianDateHelper.nowWibIsoTimestamp()
                val rawPengerjaanPhotos = fotoPengerjaan.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct().take(5)
                val persistentPhotos = rawPengerjaanPhotos.map {
                    com.example.util.PhotoStorageHelper.ensurePersistentUri(context, it)
                }.filter { it.isNotBlank() }
                val optimisticItem = current.copy(
                    status = status,
                    tanggapanPengurus = cleanTanggapan,
                    fotoPengerjaan = persistentPhotos.joinToString(","),
                    penanggapNama = cleanNamaPenanggap,
                    penanggapUsername = resolvedUsername.ifBlank { current.penanggapUsername },
                    penanggapNamaAsli = resolvedNamaAsli.ifBlank { current.penanggapNamaAsli },
                    penanggapPeran = resolvedPeran.ifBlank { current.penanggapPeran },
                    waktuTanggapan = resolvedWaktuTanggapan
                )
                baseList[index] = optimisticItem
                _aspirasiList.value = baseList
                saveToCache()

                val url = _sheetUrl.value
                val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
                val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.ASPIRASI_RESPOND, id)
                val clientIdsObj = JSONObject()
                val photoRequested = persistentPhotos.isNotEmpty()
                var anyPhotoNetworkError = persistentPhotos.any { !com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) } && !isOnline

                val processedPhotos = mutableListOf<String>()
                persistentPhotos.forEachIndexed { pIdx, uri ->
                    val clientPhotoId = PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, id, pIdx, uri)
                    clientIdsObj.put("slot_$pIdx", clientPhotoId)
                    if (pIdx > 0 && isOnline && !anyPhotoNetworkError) delay(120)
                    val uploaded = if (anyPhotoNetworkError && com.example.util.PhotoStorageHelper.isLocalUri(uri)) {
                        uri
                    } else {
                        val res = processPhotoForCloudSharing(uri, "aspirasi_solusi", clientPhotoId)
                        if (!com.example.util.PhotoStorageHelper.isPublicHttpUrl(res) && sheetsService.lastDriveUploadWasNetworkError) {
                            anyPhotoNetworkError = true
                        }
                        res
                    }
                    if (uploaded.isNotBlank()) processedPhotos.add(uploaded)
                }
                val processedFotoPengerjaan = processedPhotos.joinToString(",")
                val photoUploaded = !photoRequested || (
                    processedPhotos.size == persistentPhotos.size &&
                        processedPhotos.all { com.example.util.PhotoStorageHelper.isPublicHttpUrl(it) }
                    )

                val updatedItem = optimisticItem.copy(fotoPengerjaan = processedFotoPengerjaan)
                val updated = _aspirasiList.value.toMutableList()
                val idx = updated.indexOfFirst { it.id == id }
                if (idx != -1) updated[idx] = updatedItem
                _aspirasiList.value = updated
                saveToCache()

                val firestoreSynced = syncManager.saveAspirasi(updatedItem)
                com.example.util.RemoteNotificationTracker.markLocalAspirasiResponded(context, updatedItem)

                val notifRecipient = if (updatedItem.sembunyikanNama) "Warga RT 005" else updatedItem.nama
                com.example.util.NotificationHelper.showPushNotification(
                    context = context,
                    title = "✅ Tanggapan Pengurus RT",
                    message = "Untuk $notifRecipient: Status [$status] - $cleanTanggapan",
                    channelId = com.example.util.NotificationHelper.CHANNEL_ASPIRASI,
                    type = "ASPIRASI"
                )

                val sheetOk = if (url.isNotBlank() && isOnline && !anyPhotoNetworkError) {
                    val json = buildAspirasiSheetPayload(
                        item = updatedItem,
                        useFallbackCodec = false
                    )
                    sheetsService.sendAction(
                        url,
                        "respond_aspirasi",
                        "Aspirasi",
                        getSheetSyncKey(),
                        json,
                        id
                    )
                } else false

                if (sheetOk && !syncManager.isFirebaseConfigured()) {
                    syncManager.markAspirasiSynced(updatedItem)
                }

                val isNetworkFailure = url.isNotBlank() && (!isOnline || anyPhotoNetworkError || (!sheetOk && sheetsService.lastActionWasNetworkError))
                val shouldQueue = url.isNotBlank() && (!photoUploaded || !sheetOk) && isNetworkFailure
                if (shouldQueue) {
                    pendingUploadQueue.enqueueOrUpdate(
                        PendingUploadTask(
                            taskKey = taskKey,
                            entityType = PendingEntityType.ASPIRASI_RESPOND,
                            itemId = id,
                            action = "respond_aspirasi",
                            payloadJson = PendingUploadProcessor.aspirasiToJson(updatedItem).toString(),
                            photoClientIdsJson = clientIdsObj.toString(),
                            lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                        )
                    )
                    BackgroundSyncScheduler.triggerPendingUploadWork(context)
                } else if (sheetOk && photoUploaded) {
                    pendingUploadQueue.remove(taskKey)
                }

                CloudSaveResult(
                    localSaved = true,
                    photoRequested = photoRequested,
                    photoUploadedToCloud = photoUploaded,
                    sheetSynced = sheetOk,
                    message = buildSaveStatusMessage(
                        entityName = "Tanggapan Pengurus",
                        photoRequested = photoRequested,
                        photoUploaded = photoUploaded,
                        sheetSynced = sheetOk,
                        firestoreSynced = firestoreSynced,
                        queuedForRetry = shouldQueue
                    ),
                    isQueuedForRetry = shouldQueue,
                    isNetworkError = isNetworkFailure
                )
            } else {
                CloudSaveResult(
                    localSaved = false,
                    photoRequested = fotoPengerjaan.isNotBlank(),
                    photoUploadedToCloud = false,
                    sheetSynced = false,
                    message = "Gagal menyimpan tanggapan: data aspirasi tidak ditemukan."
                )
            }
        } finally {
            activeMutationCount.decrementAndGet()
        }
        if (saveResult.sheetSynced && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        saveResult
    }

    suspend fun deleteAspirasi(id: String): Boolean = withContext(Dispatchers.IO) {
        pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.ASPIRASI_ADD, id))
        pendingUploadQueue.remove(PendingUploadQueue.buildTaskKey(PendingEntityType.ASPIRASI_RESPOND, id))
        _aspirasiList.value = _aspirasiList.value.filter { it.id != id }
        saveToCache()

        // Sync deletion to Room Local DB and Cloud Firestore
        syncManager.deleteAspirasi(id)

        if (_sheetUrl.value.isNotBlank()) {
            sheetsService.sendAction(_sheetUrl.value, "delete", "Aspirasi", getSheetSyncKey(), JSONObject(), id)
        }
        true
    }

    // --- INVENTARIS ACTIONS (KHUSUS ADMIN INDUK) ---
    suspend fun addInventaris(keterangan: String, jumlah: String): CloudSaveResult = withContext(Dispatchers.IO) {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return@withContext CloudSaveResult(
                localSaved = false,
                photoRequested = false,
                photoUploadedToCloud = false,
                sheetSynced = false,
                message = "Fitur inventaris hanya dapat diubah oleh Admin Induk."
            )
        }
        val cleanKet = keterangan.trim()
        val cleanJumlah = jumlah.trim()
        if (cleanKet.isBlank() || cleanJumlah.isBlank()) {
            return@withContext CloudSaveResult(
                localSaved = false,
                photoRequested = false,
                photoUploadedToCloud = false,
                sheetSynced = false,
                message = "Keterangan dan jumlah inventaris wajib diisi."
            )
        }

        activeMutationCount.incrementAndGet()
        val result = try {
            val nextNo = (_inventarisList.value.maxOfOrNull { it.no } ?: 0) + 1
            val nextRow = ((_inventarisList.value.maxOfOrNull { it.rowNumber } ?: 4) + 1).coerceAtLeast(5)
            val optimistic = InventarisItem(
                no = nextNo,
                keterangan = cleanKet,
                jumlah = cleanJumlah,
                rowNumber = nextRow
            )
            val updated = (_inventarisList.value + optimistic).sortedBy { it.no }
            _inventarisList.value = updated
            saveInventarisToCache(updated)

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val payload = PendingUploadProcessor.inventarisToJson(
                item = optimistic,
                originalNo = optimistic.no,
                originalKeterangan = optimistic.keterangan,
                targetId = optimistic.stableKey
            )
            val sheetOk = if (url.isNotBlank() && isOnline) {
                sheetsService.sendAction(url, "add", "Inventaris", getSheetSyncKey(), payload)
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && !sheetOk && isNetworkFailure
            val taskKey = PendingUploadQueue.buildTaskKey(
                PendingEntityType.INVENTARIS,
                "ADD-${nextNo}-${System.currentTimeMillis()}"
            )
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.INVENTARIS,
                        itemId = optimistic.stableKey,
                        action = "add",
                        payloadJson = payload.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = false,
                photoUploadedToCloud = true,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = "Data Inventaris",
                    photoRequested = false,
                    photoUploaded = true,
                    sheetSynced = sheetOk,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
        if (result.sheetSynced && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        result
    }

    suspend fun updateInventaris(
        target: InventarisItem,
        newKeterangan: String,
        newJumlah: String
    ): CloudSaveResult = withContext(Dispatchers.IO) {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return@withContext CloudSaveResult(
                localSaved = false,
                photoRequested = false,
                photoUploadedToCloud = false,
                sheetSynced = false,
                message = "Fitur inventaris hanya dapat diubah oleh Admin Induk."
            )
        }
        val cleanKet = newKeterangan.trim()
        val cleanJumlah = newJumlah.trim()
        if (cleanKet.isBlank() || cleanJumlah.isBlank()) {
            return@withContext CloudSaveResult(
                localSaved = false,
                photoRequested = false,
                photoUploadedToCloud = false,
                sheetSynced = false,
                message = "Keterangan dan jumlah inventaris wajib diisi."
            )
        }

        activeMutationCount.incrementAndGet()
        val result = try {
            val current = _inventarisList.value.toMutableList()
            val matchIdx = current.indexOfFirst {
                (target.rowNumber >= 5 && it.rowNumber == target.rowNumber) ||
                    (it.no == target.no && it.keterangan.equals(target.keterangan, ignoreCase = true))
            }
            val updatedItem = target.copy(keterangan = cleanKet, jumlah = cleanJumlah)
            if (matchIdx != -1) {
                current[matchIdx] = updatedItem
            } else {
                current.add(updatedItem)
            }
            val sorted = current.sortedBy { it.no }
            _inventarisList.value = sorted
            saveInventarisToCache(sorted)

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val payload = PendingUploadProcessor.inventarisToJson(
                item = updatedItem,
                originalNo = target.no,
                originalKeterangan = target.keterangan,
                targetId = target.stableKey
            )
            val sheetOk = if (url.isNotBlank() && isOnline) {
                sheetsService.sendAction(url, "edit", "Inventaris", getSheetSyncKey(), payload, target.stableKey)
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && !sheetOk && isNetworkFailure
            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.INVENTARIS, target.stableKey)
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.INVENTARIS,
                        itemId = target.stableKey,
                        action = "edit",
                        payloadJson = payload.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            } else if (sheetOk) {
                pendingUploadQueue.remove(taskKey)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = false,
                photoUploadedToCloud = true,
                sheetSynced = sheetOk,
                message = buildSaveStatusMessage(
                    entityName = "Data Inventaris",
                    photoRequested = false,
                    photoUploaded = true,
                    sheetSynced = sheetOk,
                    queuedForRetry = shouldQueue
                ),
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
        if (result.sheetSynced && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        result
    }

    suspend fun deleteInventaris(target: InventarisItem): CloudSaveResult = withContext(Dispatchers.IO) {
        if (_userRole.value != UserRole.ADMIN_UTAMA) {
            return@withContext CloudSaveResult(
                localSaved = false,
                photoRequested = false,
                photoUploadedToCloud = false,
                sheetSynced = false,
                message = "Fitur inventaris hanya dapat diubah oleh Admin Induk."
            )
        }

        activeMutationCount.incrementAndGet()
        val result = try {
            val taskKey = PendingUploadQueue.buildTaskKey(PendingEntityType.INVENTARIS, target.stableKey)
            pendingUploadQueue.remove(taskKey)

            val remaining = _inventarisList.value.filterNot {
                (target.rowNumber >= 5 && it.rowNumber == target.rowNumber) ||
                    (it.no == target.no && it.keterangan.equals(target.keterangan, ignoreCase = true))
            }.sortedBy { it.no }.mapIndexed { idx, item ->
                item.copy(no = idx + 1, rowNumber = 5 + idx)
            }
            _inventarisList.value = remaining
            saveInventarisToCache(remaining)

            val url = _sheetUrl.value
            val isOnline = GoogleSheetsService.isLocalTestUrl(url) || GoogleSheetsService.isDeviceOnline(context)
            val payload = PendingUploadProcessor.inventarisToJson(
                item = target,
                originalNo = target.no,
                originalKeterangan = target.keterangan,
                targetId = target.stableKey
            )
            val sheetOk = if (url.isNotBlank() && isOnline) {
                sheetsService.sendAction(url, "delete", "Inventaris", getSheetSyncKey(), payload, target.stableKey)
            } else false

            val isNetworkFailure = url.isNotBlank() && (!isOnline || (!sheetOk && sheetsService.lastActionWasNetworkError))
            val shouldQueue = url.isNotBlank() && !sheetOk && isNetworkFailure
            if (shouldQueue) {
                pendingUploadQueue.enqueueOrUpdate(
                    PendingUploadTask(
                        taskKey = taskKey,
                        entityType = PendingEntityType.INVENTARIS,
                        itemId = target.stableKey,
                        action = "delete",
                        payloadJson = payload.toString(),
                        lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    )
                )
                BackgroundSyncScheduler.triggerPendingUploadWork(context)
            }

            CloudSaveResult(
                localSaved = true,
                photoRequested = false,
                photoUploadedToCloud = true,
                sheetSynced = sheetOk,
                message = if (sheetOk) {
                    "Data Inventaris berhasil dihapus dari Spreadsheet!"
                } else if (shouldQueue) {
                    "Data Inventaris dihapus di HP. Menunggu jaringan / dalam antrean kirim ulang."
                } else {
                    "Data Inventaris dihapus di HP, namun gagal menghapus dari Spreadsheet."
                },
                isQueuedForRetry = shouldQueue,
                isNetworkError = isNetworkFailure
            )
        } finally {
            activeMutationCount.decrementAndGet()
        }
        if (result.sheetSynced && _sheetUrl.value.isNotBlank()) {
            syncWithSheet(force = true)
        }
        result
    }

    suspend fun testSpreadsheetConnection(customUrl: String? = null): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val targetUrl = customUrl?.trim()?.takeIf { it.isNotBlank() } ?: _sheetUrl.value
        if (targetUrl.isBlank()) return@withContext Pair(false, "URL Google Apps Script belum diisi!")
        if (targetUrl.contains("script.google.com/macros/s/")) {
            updateSheetUrlOnly(targetUrl)
        } else {
            sheetsService.resetCapabilityCache()
        }
        val result = sheetsService.testConnectionDetailed(targetUrl)
        if (result.reachable && result.capabilities != null) {
            val caps = result.capabilities
            syncHealthState = syncHealthState.copy(
                isSyncing = false,
                hasVerifiedScriptStatus = true,
                lastSyncSucceeded = result.ok,
                scriptVersion = caps.effectiveVersion,
                driveAuthorized = caps.driveAuthorized,
                lastErrorMessage = if (result.ok) null else result.message
            )
            if (result.ok) {
                lastSuccessfulSyncTimeMs = System.currentTimeMillis()
            }
            applySyncHealthEvaluation()
            if (result.ok && targetUrl == _sheetUrl.value) {
                repositoryScope.launch {
                    syncWithSheet(force = true)
                }
            }
        }
        Pair(result.ok, result.message)
    }

    suspend fun backupAllToSpreadsheet(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val url = _sheetUrl.value
        if (url.isBlank()) return@withContext Pair(false, "URL Google Apps Script belum diisi!")
        if (url.contains("docs.google.com/spreadsheets")) {
            return@withContext Pair(
                false,
                "URL yang dimasukkan adalah link lembar kerja browser. Diperlukan URL Web App Google Apps Script (/exec) agar Google mengizinkan backup data."
            )
        }

        sheetsService.resetCapabilityCache()
        activeMutationCount.incrementAndGet()
        try {
            // 1. Unggah seluruh foto lokal yang tersisa ke Cloud/Drive lalu perbarui state & cache
            val resolvedKas = _kasList.value.map { k ->
                val cloudUrl = if (k.buktiFoto.isNotBlank()) processPhotoForCloudSharing(k.buktiFoto, "kas_bukti") else ""
                k.copy(buktiFoto = cloudUrl)
            }
            _kasList.value = resolvedKas

            val resolvedPgr = _pengurusList.value.map { p ->
                val cloudUrl = if (p.foto.isNotBlank()) processPhotoForCloudSharing(p.foto, "pengurus") else ""
                p.copy(foto = cloudUrl)
            }
            _pengurusList.value = resolvedPgr

            val resolvedGal = _galeriList.value.map { g ->
                val rawPhotos = com.example.util.GaleriMultiPhotoHelper.enforceMaxPhotos(
                    g.foto.split(","),
                    GaleriSheetColumns.MAX_PHOTO_SLOTS
                ).photos
                val cloudUrls = rawPhotos.map { processPhotoForCloudSharing(it, "galeri") }
                    .filter { GaleriSheetColumns.isValidPhotoValue(it) }
                    .distinct()
                    .take(GaleriSheetColumns.MAX_PHOTO_SLOTS)
                g.copy(foto = cloudUrls.joinToString(","))
            }
            _galeriList.value = resolvedGal

            val resolvedAsp = _aspirasiList.value.map { a ->
                val rawMasalah = a.fotoMasalah.split(",").map { it.trim() }.filter { it.isNotBlank() }.take(5)
                val masalahUrl = rawMasalah.map { processPhotoForCloudSharing(it, "aspirasi_masalah") }
                    .filter { it.isNotBlank() }
                    .joinToString(",")
                val rawSolusi = a.fotoPengerjaan.split(",").map { it.trim() }.filter { it.isNotBlank() }.take(5)
                val solusiUrl = rawSolusi.map { processPhotoForCloudSharing(it, "aspirasi_solusi") }
                    .filter { it.isNotBlank() }
                    .joinToString(",")
                a.copy(fotoMasalah = masalahUrl, fotoPengerjaan = solusiUrl)
            }
            _aspirasiList.value = resolvedAsp
            saveToCache()

            // 2. Susun payload bulk backup dengan rumus =IMAGE("URL")
            val kasPayloads = resolvedKas.map { k ->
                val fotoFormula = toSheetImageFormula(k.buktiFoto)
                k.id to JSONObject().apply {
                    put("id", k.id)
                    put("tanggal", k.tanggal)
                    put("periode_bulan", k.periodeBulan)
                    put("periodeBulan", k.periodeBulan)
                    put("kategori", k.kategori)
                    put("keterangan", k.keterangan)
                    put("masuk", k.masuk)
                    put("keluar", k.keluar)
                    put("saldo", k.effectiveSaldo)
                    put("jumlah", k.effectiveSaldo)
                    put("bukti_foto", fotoFormula)
                    put("buktiFoto", fotoFormula)
                }
            }
            val pgrPayloads = resolvedPgr.map { p ->
                p.id to JSONObject().apply {
                    put("id", p.id)
                    put("jabatan", p.jabatan)
                    put("nama", p.nama)
                    put("noHp", p.noHp)
                    put("alamat", p.alamat)
                    put("masaBakti", p.masaBakti)
                    put("foto", toSheetImageFormula(p.foto))
                }
            }
            val undPayloads = _undanganList.value.map { u ->
                val resolvedFoto = if (u.foto.isNotBlank()) processPhotoForCloudSharing(u.foto, "undangan_foto") else ""
                u.id to buildUndanganJson(u.copy(foto = resolvedFoto), forSheet = true)
            }
            val supportsMultiPhotoCols = sheetsService.supportsMultiPhotoColumns(url)
            val galCombinedPayloads = resolvedGal.map { g ->
                val fixedSlots = com.example.util.GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                    g.foto.split(","),
                    forSheet = true,
                    maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
                )
                g.id to com.example.util.GaleriMultiPhotoHelper.buildCombinedRowPayload(g, fixedSlots)
            }
            val aspPayloads = resolvedAsp.map { a ->
                a.id to buildAspirasiSheetPayload(a, useFallbackCodec = false)
            }
            val invPayloads = _inventarisList.value.map { inv ->
                inv.stableKey to PendingUploadProcessor.inventarisToJson(
                    item = inv,
                    originalNo = inv.no,
                    originalKeterangan = inv.keterangan,
                    targetId = inv.stableKey
                )
            }

            if (supportsMultiPhotoCols) {
                val bulkJson = JSONObject().apply {
                    put("kas", JSONArray().apply { kasPayloads.forEach { put(it.second) } })
                    put("pengurus", JSONArray().apply { pgrPayloads.forEach { put(it.second) } })
                    put("undangan", JSONArray().apply { undPayloads.forEach { put(it.second) } })
                    put("galeri", JSONArray().apply { galCombinedPayloads.forEach { put(it.second) } })
                    put("aspirasi", JSONArray().apply { aspPayloads.forEach { put(it.second) } })
                    put("inventaris", JSONArray().apply { invPayloads.forEach { put(it.second) } })
                }

                val bulkOk = sheetsService.backupAll(url, getSheetSyncKey(), bulkJson)
                val totalBulkItems = kasPayloads.size + pgrPayloads.size + undPayloads.size + galCombinedPayloads.size + aspPayloads.size + invPayloads.size

                if (bulkOk) {
                    localUnsyncedGaleriIds.clear()
                    return@withContext Pair(true, "Berhasil membackup $totalBulkItems data (termasuk semua foto Galeri, Kas RT, Pengurus, Aspirasi & Inventaris) ke spreadsheet!")
                }
            }

            // Upsert seluruh tab satu per satu (memakai action=edit agar tidak duplikat; Galeri selalu 1 baris A-P)
            val galTargetPayloads = galCombinedPayloads
            val totalItems = kasPayloads.size + pgrPayloads.size + undPayloads.size + galTargetPayloads.size + aspPayloads.size + invPayloads.size
            var successCount = 0
            for ((id, json) in kasPayloads) {
                if (sheetsService.sendAction(url, "edit", "Kas_RT", getSheetSyncKey(), json, id)) successCount++
            }
            for ((id, json) in pgrPayloads) {
                if (sheetsService.sendAction(url, "edit", "Pengurus", getSheetSyncKey(), json, id)) successCount++
            }
            for ((id, json) in undPayloads) {
                if (sheetsService.sendAction(url, "edit", "Undangan", getSheetSyncKey(), json, id)) successCount++
            }
            galTargetPayloads.forEachIndexed { idx, (rowId, json) ->
                if (idx > 0) delay(120)
                if (sheetsService.sendAction(url, "edit", "Galeri", getSheetSyncKey(), json, rowId)) {
                    val baseId = com.example.util.GaleriMultiPhotoHelper.baseGaleriId(rowId)
                    localUnsyncedGaleriIds.remove(baseId)
                    val formulaUrl = com.example.util.PhotoStorageHelper.extractUrlFromFormula(json.optString("foto", ""))
                    if (formulaUrl.isNotBlank()) {
                        knownGaleriSheetPhotos[rowId] = formulaUrl
                    }
                    successCount++
                }
            }
            for ((id, json) in aspPayloads) {
                if (sheetsService.sendAction(url, "edit", "Aspirasi", getSheetSyncKey(), json, id)) successCount++
            }
            for ((id, json) in invPayloads) {
                if (sheetsService.sendAction(url, "edit", "Inventaris", getSheetSyncKey(), json, id)) successCount++
            }

            if (successCount > 0 || totalItems == 0) {
                Pair(true, "Berhasil membackup $successCount dari $totalItems baris data (termasuk semua foto Galeri) ke Google Spreadsheet 'Aplikasi_Warga'!")
            } else {
                Pair(false, "Gagal membackup data ke Spreadsheet. Periksa URL Apps Script & izin akses 'Anyone'.")
            }
        } catch (e: Exception) {
            Pair(false, "Gagal backup: ${e.localizedMessage}")
        } finally {
            activeMutationCount.decrementAndGet()
        }
    }

    // --- CACHE & INITIAL DATA ---
    private fun saveToCache() {
        try {
            val editor = prefs.edit()
            // Save Kas
            val kasArr = JSONArray()
            _kasList.value.forEach { item ->
                kasArr.put(JSONObject().apply {
                    put("id", item.id)
                    put("tanggal", item.tanggal)
                    put("periode_bulan", item.periodeBulan)
                    put("kategori", item.kategori)
                    put("keterangan", item.keterangan)
                    put("masuk", item.masuk)
                    put("keluar", item.keluar)
                    put("saldo", item.effectiveSaldo)
                    put("jumlah", item.effectiveSaldo)
                    put("bukti_foto", item.buktiFoto)
                    put("buktiFoto", item.buktiFoto)
                })
            }
            editor.putString("cache_kas", kasArr.toString())

            // Save Pengurus
            val pgrArr = JSONArray()
            _pengurusList.value.forEach { item ->
                pgrArr.put(JSONObject().apply {
                    put("id", item.id)
                    put("jabatan", item.jabatan)
                    put("nama", item.nama)
                    put("noHp", item.noHp)
                    put("alamat", item.alamat)
                    put("masaBakti", item.masaBakti)
                    put("foto", item.foto)
                })
            }
            editor.putString("cache_pengurus", pgrArr.toString())

            // Save Undangan
            val undArr = JSONArray()
            _undanganList.value.forEach { item ->
                undArr.put(buildUndanganJson(item))
            }
            editor.putString("cache_undangan", undArr.toString())

            // Save Galeri (Kolom A..P: Foto_1..Foto_10 + Petugas)
            editor.putString("cache_galeri", buildGaleriCacheJsonArray(_galeriList.value).toString())

            // Save Aspirasi
            val aspArr = JSONArray()
            _aspirasiList.value.forEach { item ->
                aspArr.put(JSONObject().apply {
                    put("id", item.id)
                    put("tanggal", item.tanggal)
                    put("nama", item.nama)
                    put("noRumah", item.noRumah)
                    put("sembunyikanNama", item.sembunyikanNama)
                    put("kategori", item.kategori)
                    put("pesan", item.pesan)
                    put("fotoMasalah", item.fotoMasalah)
                    put("status", item.status)
                    put("tanggapanPengurus", item.tanggapanPengurus)
                    put("fotoPengerjaan", item.fotoPengerjaan)
                    put("penanggapNama", item.penanggapNama)
                    put("penanggapUsername", item.penanggapUsername)
                    put("penanggapNamaAsli", item.penanggapNamaAsli)
                    put("penanggapPeran", item.penanggapPeran)
                    put("waktuTanggapan", item.waktuTanggapan)
                })
            }
            editor.putString("cache_aspirasi", aspArr.toString())

            // Save Inventaris
            editor.putString("cache_inventaris", buildInventarisCacheJsonArray(_inventarisList.value).toString())
            editor.apply()
        } catch (_: Exception) {}
    }

    private fun saveKasToCache(items: List<KasItem>) {
        try {
            val kasArr = JSONArray()
            items.forEach { item ->
                kasArr.put(JSONObject().apply {
                    put("id", item.id)
                    put("tanggal", item.tanggal)
                    put("periode_bulan", item.periodeBulan)
                    put("kategori", item.kategori)
                    put("keterangan", item.keterangan)
                    put("masuk", item.masuk)
                    put("keluar", item.keluar)
                    put("saldo", item.effectiveSaldo)
                    put("jumlah", item.effectiveSaldo)
                    put("bukti_foto", item.buktiFoto)
                    put("buktiFoto", item.buktiFoto)
                })
            }
            prefs.edit().putString("cache_kas", kasArr.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun buildGaleriCacheJsonArray(items: List<GaleriItem>): JSONArray {
        val galArr = JSONArray()
        items.forEach { item ->
            val fixedSlots = com.example.util.GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                rawPhotos = item.foto.split(","),
                forSheet = false,
                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
            )
            galArr.put(JSONObject().apply {
                put("id", item.id)
                put("tanggal", item.tanggal)
                put("judul", item.judul)
                put("kategori", item.kategori)
                put("keterangan", item.keterangan)
                put("foto", fixedSlots.filter { it.isNotBlank() }.joinToString(","))
                for (slotIdx in 0 until GaleriSheetColumns.MAX_PHOTO_SLOTS) {
                    put("Foto_${slotIdx + 1}", fixedSlots[slotIdx])
                }
                put("petugas", item.petugas)
                put("Petugas", item.petugas)
            })
        }
        return galArr
    }

    private fun saveGaleriToCache(items: List<GaleriItem>) {
        try {
            prefs.edit().putString("cache_galeri", buildGaleriCacheJsonArray(items).toString()).apply()
        } catch (_: Exception) {}
    }

    private fun saveAspirasiToCache(items: List<AspirasiItem>) {
        try {
            val aspArr = JSONArray()
            items.forEach { item ->
                aspArr.put(JSONObject().apply {
                    put("id", item.id)
                    put("tanggal", item.tanggal)
                    put("nama", item.nama)
                    put("noRumah", item.noRumah)
                    put("sembunyikanNama", item.sembunyikanNama)
                    put("kategori", item.kategori)
                    put("pesan", item.pesan)
                    put("fotoMasalah", item.fotoMasalah)
                    put("status", item.status)
                    put("tanggapanPengurus", item.tanggapanPengurus)
                    put("fotoPengerjaan", item.fotoPengerjaan)
                    put("penanggapNama", item.penanggapNama)
                    put("penanggapUsername", item.penanggapUsername)
                    put("penanggapNamaAsli", item.penanggapNamaAsli)
                    put("penanggapPeran", item.penanggapPeran)
                    put("waktuTanggapan", item.waktuTanggapan)
                })
            }
            prefs.edit().putString("cache_aspirasi", aspArr.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun buildInventarisCacheJsonArray(items: List<InventarisItem>): JSONArray {
        val invArr = JSONArray()
        items.forEach { item ->
            invArr.put(JSONObject().apply {
                put("no", item.no)
                put("keterangan", item.keterangan)
                put("jumlah", item.jumlah)
                put("rowNumber", item.rowNumber)
            })
        }
        return invArr
    }

    private fun saveInventarisToCache(items: List<InventarisItem>) {
        try {
            prefs.edit().putString("cache_inventaris", buildInventarisCacheJsonArray(items).toString()).apply()
        } catch (_: Exception) {}
    }

    private fun loadFromCache() {
        try {
            val kasJson = prefs.getString("cache_kas", null)
            if (!kasJson.isNullOrBlank()) {
                val arr = JSONArray(kasJson)
                val list = mutableListOf<KasItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val tgl = obj.optString("tanggal", "")
                    val periode = obj.optString("periode_bulan", obj.optString("periodeBulan", ""))
                        .ifBlank { com.example.util.KasRecapHelper.resolvePeriodeKey("", tgl) }
                    val saldoVal = obj.optLong("saldo", obj.optLong("jumlah", 0L))
                    list.add(KasItem(
                        id = obj.getString("id"),
                        tanggal = tgl,
                        periodeBulan = periode,
                        kategori = obj.optString("kategori", ""),
                        keterangan = obj.optString("keterangan", ""),
                        masuk = obj.optLong("masuk", 0L),
                        keluar = obj.optLong("keluar", 0L),
                        saldo = saldoVal,
                        jumlah = saldoVal,
                        buktiFoto = obj.optString("bukti_foto", obj.optString("buktiFoto", ""))
                    ))
                }
                _kasList.value = recalculateKasBalances(list)
            }

            val pgrJson = prefs.getString("cache_pengurus", null)
            if (!pgrJson.isNullOrBlank()) {
                val arr = JSONArray(pgrJson)
                val list = mutableListOf<PengurusItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    list.add(PengurusItem(
                        id = obj.getString("id"),
                        jabatan = obj.getString("jabatan"),
                        nama = obj.getString("nama"),
                        noHp = obj.getString("noHp"),
                        alamat = obj.getString("alamat"),
                        masaBakti = obj.getString("masaBakti"),
                        foto = obj.optString("foto", "")
                    ))
                }
                _pengurusList.value = list
                refreshActiveRoleDisplayName()
            }

            val undJson = prefs.getString("cache_undangan", null)
            if (!undJson.isNullOrBlank()) {
                val arr = JSONArray(undJson)
                val list = mutableListOf<UndanganItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val rawKet = obj.optString("keterangan")
                    val marker = com.example.util.ReminderCodec.parseMarker(rawKet)
                    val pMenit = obj.optInt("pengingatMenit", marker?.minutes ?: 0)
                    val pTarget = obj.optLong("pengingatTargetMillis", marker?.targetMillis ?: 0L)
                    val pActivated = obj.optLong("pengingatActivatedMillis", marker?.activatedMillis ?: 0L)
                    val pAktif = obj.optBoolean("pengingatAktif", pMenit > 0 && pTarget > 0L)
                    list.add(UndanganItem(
                        id = obj.getString("id"),
                        judul = obj.getString("judul"),
                        tanggal = obj.getString("tanggal"),
                        waktu = obj.optString("waktu"),
                        lokasi = obj.optString("lokasi"),
                        keterangan = rawKet,
                        tipe = obj.optString("tipe", if (obj.optString("judul").startsWith("[Pengumuman]", ignoreCase = true)) "Pengumuman" else "Undangan"),
                        pengingatMenit = pMenit,
                        pengingatAktif = pAktif,
                        pengingatTargetMillis = pTarget,
                        pengingatActivatedMillis = pActivated,
                        foto = obj.optString("foto", "")
                    ))
                }
                _undanganList.value = list
            }

            val galJson = prefs.getString("cache_galeri", null)
            if (!galJson.isNullOrBlank()) {
                val arr = JSONArray(galJson)
                val list = mutableListOf<GaleriItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val slotPhotos = (1..GaleriSheetColumns.MAX_PHOTO_SLOTS)
                        .map { idx -> obj.optString("Foto_$idx", obj.optString("foto$idx", "")) }
                        .filter { GaleriSheetColumns.isValidPhotoValue(it) }
                    val fotoList = if (slotPhotos.isNotEmpty()) {
                        slotPhotos.distinct().take(GaleriSheetColumns.MAX_PHOTO_SLOTS)
                    } else {
                        GaleriSheetColumns.splitPhotoSlots(obj.optString("foto", ""))
                    }
                    // Jika seluruh foto hanya berisi file:// lokal dari perangkat lain yang tidak ada di HP ini, abaikan
                    val allMissingLocalFiles = fotoList.isNotEmpty() && fotoList.all { uri ->
                        uri.startsWith("file://") && !java.io.File(android.net.Uri.parse(uri).path ?: "").exists()
                    }
                    if (allMissingLocalFiles) {
                        continue
                    }
                    list.add(GaleriItem(
                        id = obj.optString("id", obj.optString("ID", "")),
                        tanggal = obj.optString("tanggal", obj.optString("Tanggal", "")),
                        judul = obj.optString("judul", obj.optString("Judul", "")),
                        kategori = obj.optString("kategori", obj.optString("Kategori", "Dokumentasi")),
                        keterangan = obj.optString("keterangan", obj.optString("Keterangan", "")),
                        foto = fotoList.joinToString(","),
                        petugas = obj.optString("petugas", obj.optString("Petugas", ""))
                    ))
                }
                _galeriList.value = com.example.util.GaleriMultiPhotoHelper.mergeGroupedGaleriRows(list)
            }

            val aspJson = prefs.getString("cache_aspirasi", null)
            if (!aspJson.isNullOrBlank()) {
                val arr = JSONArray(aspJson)
                val list = mutableListOf<AspirasiItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val nama = obj.getString("nama")
                    if (nama.contains("Mulyadi") || nama.contains("Siti Fatimah") || nama.contains("Blok B")) {
                        continue
                    }
                    val rawTanggapanCache = obj.optString("tanggapanPengurus", obj.optString("Tanggapan_pengurus", ""))
                    val parsedCacheMeta = com.example.util.AspirasiReplyCodec.parseAndStrip(rawTanggapanCache)
                    val cachedMasalah = AspirasiSheetColumns.splitPhotoSlots(
                        obj.optString("fotoMasalah", "")
                            .ifBlank {
                                listOf(
                                    obj.optString("Foto_Masalah_1", ""),
                                    obj.optString("Foto_Masalah_2", ""),
                                    obj.optString("Foto_Masalah_3", ""),
                                    obj.optString("Foto_Masalah_4", ""),
                                    obj.optString("Foto_Masalah_5", "")
                                ).filter { it.isNotBlank() }.joinToString(",")
                            }
                    ).joinToString(",")
                    val cachedPengerjaan = AspirasiSheetColumns.splitPhotoSlots(
                        obj.optString("fotoPengerjaan", "")
                            .ifBlank {
                                listOf(
                                    obj.optString("Foto_pengerjaan_1", ""),
                                    obj.optString("Foto_pengerjaan_2", ""),
                                    obj.optString("Foto_pengerjaan_3", ""),
                                    obj.optString("Foto_pengerjaan_4", ""),
                                    obj.optString("Foto_pengerjaan_5", "")
                                ).filter { it.isNotBlank() }.joinToString(",")
                            }
                    ).joinToString(",")
                    list.add(AspirasiItem(
                        id = obj.optString("id", obj.optString("ID", "")),
                        tanggal = obj.optString("tanggal", obj.optString("Tanggal", "")),
                        nama = nama,
                        kategori = obj.optString("kategori", obj.optString("Kategori", "Masukan/Saran")).ifBlank { "Masukan/Saran" },
                        pesan = obj.optString("pesan", obj.optString("Pesan", "")),
                        fotoMasalah = cachedMasalah,
                        status = obj.optString("status", obj.optString("Status", "Menunggu")).ifBlank { "Menunggu" },
                        penanggapNama = obj.optString("penanggapNama", obj.optString("Nama_Pengurus", ""))
                            .ifBlank { parsedCacheMeta.penanggapNama },
                        tanggapanPengurus = parsedCacheMeta.cleanTanggapan,
                        fotoPengerjaan = cachedPengerjaan,
                        noRumah = obj.optString("noRumah", ""),
                        sembunyikanNama = obj.optBoolean("sembunyikanNama", false),
                        penanggapUsername = obj.optString("penanggapUsername", ""),
                        penanggapNamaAsli = obj.optString("penanggapNamaAsli", ""),
                        penanggapPeran = obj.optString("penanggapPeran", "")
                            .ifBlank { parsedCacheMeta.penanggapPeran },
                        waktuTanggapan = obj.optString("waktuTanggapan", "")
                            .ifBlank { parsedCacheMeta.waktuTanggapan }
                    ))
                }
                if (list.isNotEmpty()) {
                    _aspirasiList.value = list
                }
            }

            val invJson = prefs.getString("cache_inventaris", null)
            if (!invJson.isNullOrBlank()) {
                val arr = JSONArray(invJson)
                val list = mutableListOf<InventarisItem>()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val ket = obj.optString("keterangan", obj.optString("Keterangan", "")).trim()
                    val jml = obj.optString("jumlah", obj.optString("Jumlah", "")).trim()
                    if (ket.isBlank() && jml.isBlank()) continue
                    list.add(
                        InventarisItem(
                            no = obj.optInt("no", obj.optInt("No", i + 1)),
                            keterangan = ket,
                            jumlah = jml,
                            rowNumber = obj.optInt("rowNumber", 5 + i)
                        )
                    )
                }
                _inventarisList.value = list.sortedBy { it.no }
            }
        } catch (_: Exception) {}
    }

    private fun loadInitialDummyData() {
        // Data awal sinkron dengan data riil Google Spreadsheet & HP Admin:
        // Saldo Masuk: Rp 1.560.000, Keluar: Rp 260.000, Saldo Kas: Rp 1.300.000!
        _kasList.value = listOf(
            KasItem(
                id = "KAS-01",
                tanggal = "2026-11-08",
                periodeBulan = "2026-11",
                kategori = "Donatur",
                keterangan = "donatur",
                masuk = 500000L,
                keluar = 0L,
                saldo = 500000L,
                jumlah = 500000L,
                buktiFoto = ""
            ),
            KasItem(
                id = "KAS-02",
                tanggal = "2026-11-10",
                periodeBulan = "2026-11",
                kategori = "Iuran Warga",
                keterangan = "prelek",
                masuk = 60000L,
                keluar = 0L,
                saldo = 560000L,
                jumlah = 560000L,
                buktiFoto = ""
            ),
            KasItem(
                id = "KAS-03",
                tanggal = "2026-11-10",
                periodeBulan = "2026-11",
                kategori = "Operasional",
                keterangan = "Pengeluaran Operasional / Kas RT",
                masuk = 0L,
                keluar = 260000L,
                saldo = 300000L,
                jumlah = 300000L,
                buktiFoto = ""
            ),
            KasItem(
                id = "KAS-04",
                tanggal = "2026-11-10",
                periodeBulan = "2026-11",
                kategori = "Donatur",
                keterangan = "donasi dr bpk cecep",
                masuk = 1000000L,
                keluar = 0L,
                saldo = 1300000L,
                jumlah = 1300000L,
                buktiFoto = ""
            )
        )

        _pengurusList.value = listOf(
            PengurusItem(
                id = "PGR-01",
                jabatan = "Sekertaris",
                nama = "Adithiawan Wijaksana",
                noHp = "+6281294849796",
                alamat = "No. 31",
                masaBakti = "2026 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-02",
                jabatan = "Bendahara",
                nama = "Riyad",
                noHp = "+6281318920658",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-03",
                jabatan = "Humas",
                nama = "Cecep",
                noHp = "+6285774001599",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-04",
                jabatan = "SDM",
                nama = "Robi",
                noHp = "+6281319608958",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-05",
                jabatan = "Ekonomi kemasyarakatan",
                nama = "Subur",
                noHp = "+6281535370503",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-06",
                jabatan = "Agama Sosial Budaya",
                nama = "Sarmad",
                noHp = "+6285810883689",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-07",
                jabatan = "Ketentraman dan Pelayanan Umum",
                nama = "Deni",
                noHp = "+6281383157648",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-08",
                jabatan = "Pemberdayaan perempuan dan anak",
                nama = "Anisa",
                noHp = "",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            ),
            PengurusItem(
                id = "PGR-09",
                jabatan = "Ketua RT",
                nama = "Ketua RT 005 / RW 011",
                noHp = "",
                alamat = "RT 005 / RW 011",
                masaBakti = "2025 - 2030",
                foto = ""
            )
        )

        _undanganList.value = listOf(
            UndanganItem(
                id = "PGM-01",
                judul = "Laporan Transparansi Kas & Gotong Royong Lingkungan RT 005",
                tanggal = "2026-11-10",
                waktu = "24 Jam",
                lokasi = "Wilayah RT 005 / RW 011",
                keterangan = "Kas RT periode berjalan Rp 1.300.000 (Pemasukan: Rp 1.560.000, Pengeluaran: Rp 260.000). Terima kasih atas partisipasi aktif seluruh warga RT 005/011 Mulyaharja.",
                tipe = "Pengumuman"
            ),
            UndanganItem(
                id = "UND-01",
                judul = "acara ngaliwet",
                tanggal = "2026-11-10",
                waktu = "19:30 WIB",
                lokasi = "lap badminton",
                keterangan = "silaturahmi dan ngaliwet bareng warga",
                tipe = "Undangan"
            )
        )

        // Galeri dimulai dalam kondisi bersih (kosong) sesuai permintaan,
        // agar admin dapat mengunggah foto kegiatan asli yang langsung tersinkron ke semua warga.
        _galeriList.value = emptyList()

        // Aspirasi andi persis sesuai data dari HP Admin Induk & Spreadsheet
        _aspirasiList.value = listOf(
            AspirasiItem(
                id = "ASP-TEST",
                tanggal = "2026-11-10",
                nama = "andi",
                kategori = "Masukan/Saran",
                pesan = "kabel lampu sudah mulai keropos",
                fotoMasalah = "",
                status = "Selesai",
                tanggapanPengurus = "ok terima kasih masukan nya akan segera dikondisikan",
                fotoPengerjaan = ""
            )
        )
        saveToCache()
    }
}
