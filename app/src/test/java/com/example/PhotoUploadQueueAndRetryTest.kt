package com.example

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.model.AspirasiItem
import com.example.data.model.CloudSaveResult
import com.example.data.model.GaleriItem
import com.example.data.model.UserRole
import com.example.data.repository.WargaRepository
import com.example.data.source.GoogleAppsScriptTemplate
import com.example.data.source.GoogleSheetsService
import com.example.data.sync.PendingUploadQueue
import com.example.ui.components.PendingUploadQueueBanner
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.viewmodel.WargaViewModel
import com.example.util.PhotoStorageHelper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PhotoUploadQueueAndRetryTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(PendingUploadQueue.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        runBlocking {
            AppDatabase.getDatabase(context).galeriDao().clearAllGaleri()
            AppDatabase.getDatabase(context).aspirasiDao().clearAllAspirasi()
        }
    }

    private fun createTempJpegFile(name: String, width: Int, height: Int): String {
        val dir = File(context.filesDir, "warga_photos").apply { mkdirs() }
        val file = File(dir, name)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.rgb(40, 120, 200))
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        }
        bmp.recycle()
        return Uri.fromFile(file).toString()
    }

    private fun parseQueryParam(rawQuery: String, key: String): String {
        val queryPart = rawQuery.substringAfter("?", "")
        return queryPart.split("&")
            .mapNotNull {
                val idx = it.indexOf("=")
                if (idx <= 0) null
                else URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
            }
            .firstOrNull { it.first == key }?.second.orEmpty()
    }

    private fun parseFormParam(formBody: String, key: String): String {
        return formBody.split("&")
            .mapNotNull {
                val idx = it.indexOf("=")
                if (idx <= 0) null
                else URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
            }
            .firstOrNull { it.first == key }?.second.orEmpty()
    }

    private suspend fun withLocalHttpServer(
        handler: (method: String, pathAndQuery: String, body: String) -> Pair<Int, String>,
        block: suspend (baseUrl: String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/exec") { exchange ->
            val requestBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val uri = exchange.requestURI.toString()
            val (statusCode, responseBody) = handler(exchange.requestMethod, uri, requestBody)
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}/exec")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun photoCompression_resizesToMax1200pxAndLightBase64Payload() {
        val largeUri = createTempJpegFile("large_test.jpg", 2400, 1600)
        val compressedBytes = PhotoStorageHelper.compressAndGetImageBytes(
            context = context,
            uriOrPath = largeUri,
            maxDimension = PhotoStorageHelper.UPLOAD_MAX_WIDTH,
            quality = PhotoStorageHelper.UPLOAD_JPEG_QUALITY,
            maxBytes = PhotoStorageHelper.UPLOAD_MAX_PAYLOAD_BYTES
        )
        assertNotNull(compressedBytes)
        assertTrue(compressedBytes!!.isNotEmpty())
        assertTrue(
            "Compressed size (${compressedBytes.size}) should fit <= ${PhotoStorageHelper.UPLOAD_MAX_PAYLOAD_BYTES}",
            compressedBytes.size <= PhotoStorageHelper.UPLOAD_MAX_PAYLOAD_BYTES
        )

        val decoded = BitmapFactory.decodeByteArray(compressedBytes, 0, compressedBytes.size)
        assertNotNull(decoded)
        assertTrue("Width ${decoded.width} should be <= 1200", decoded.width <= 1200)
        assertTrue("Height ${decoded.height} should be <= 800", decoded.height <= 800)

        val base64 = PhotoStorageHelper.encodeUriToBase64(context, largeUri)
        assertTrue(base64.startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun appsScriptTemplate_containsIdempotentUpsertAndPhotoDedup() {
        val script = GoogleAppsScriptTemplate.SCRIPT_CODE
        assertTrue(script.contains("function upsertStandardRowById(sheet, sheetName, data, targetId)"))
        assertTrue(script.contains("PHOTO_DEDUP_"))
        assertTrue(script.contains("clientPhotoId"))
        assertTrue(script.contains("upsertStandardRowById(sheet, sheetName, data, params.targetId)"))
    }

    @Test
    fun networkFailure_enqueuesUploadWithoutModalDialogAndDeduplicatesSnackbars() = runBlocking {
        val photo1 = createTempJpegFile("net_fail_1.jpg", 1400, 1000)

        withLocalHttpServer({ _, uri, body ->
            val action = parseQueryParam(uri, "action").ifBlank { parseFormParam(body, "action") }
            if (action.isBlank()) {
                // Initial doGet sync
                200 to """{"status":"success","version":9,"driveAuthorized":true,"kas":[],"pengurus":[],"undangan":[],"galeri":[],"aspirasi":[]}"""
            } else {
                // Simulate temporary server/network failure (HTTP 503) on upload/add
                503 to "Service Unavailable"
            }
        }) { mockUrl ->
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly(mockUrl)
            repo.setRole(UserRole.ADMIN_UTAMA)

            val result = repo.addGaleri(
                GaleriItem(
                    id = "GAL-QUEUE-1",
                    tanggal = "2026-11-29",
                    judul = "Kerja Bakti Minggu",
                    kategori = "Kebersihan",
                    keterangan = "Pembersihan saluran",
                    foto = photo1,
                    petugas = "Adhit"
                )
            )
            assertTrue(result.localSaved)
            assertFalse(result.sheetSynced)
            assertTrue(result.isQueuedForRetry)
            assertTrue(result.isNetworkError)
            assertTrue(result.message.contains("antrean kirim ulang", ignoreCase = true))
            assertFalse(result.message.contains("Unable to resolve host", ignoreCase = true))
            assertEquals(1, repo.pendingUploadCount.value)

            // ViewModel tidak boleh memunculkan dialog warning modal untuk error jaringan
            val app = ApplicationProvider.getApplicationContext<Application>()
            val vm = WargaViewModel(app)
            vm.repository.setRole(UserRole.ADMIN_UTAMA)
            vm.handleCloudSaveResult(result)
            assertNull(vm.photoUploadWarning.value)
            assertNotNull(vm.snackbarMessage.value)

            // Panggilan kedua dengan pesan jaringan identik di-deduplikasi (setelah clear tidak dikirim ulang dalam jeda 8 detik)
            vm.clearSnackbar()
            vm.handleCloudSaveResult(result)
            assertNull(vm.snackbarMessage.value)
        }
    }

    @Test
    fun retryPendingUploads_preservesAlreadyUploadedPhotoAndPreventsDuplicateRows() = runBlocking {
        val photo1 = createTempJpegFile("retry_slot_1.jpg", 1500, 1000)
        val photo2 = createTempJpegFile("retry_slot_2.jpg", 1500, 1000)
        val serverHealthy = AtomicBoolean(false)
        val uploadedClientIds = CopyOnWriteArrayList<String>()
        val galeriRowsById = linkedMapOf<String, JSONObject>()

        withLocalHttpServer({ _, uri, body ->
            val action = parseQueryParam(uri, "action").ifBlank { parseFormParam(body, "action") }
            val sheet = parseQueryParam(uri, "sheet").ifBlank { parseFormParam(body, "sheet") }
            val dataStr = parseQueryParam(uri, "data").ifBlank { parseFormParam(body, "data") }
            val targetId = parseQueryParam(uri, "targetId").ifBlank { parseFormParam(body, "targetId") }

            when (action) {
                "upload_photo" -> {
                    val json = JSONObject(dataStr)
                    val clientId = json.optString("clientPhotoId")
                    val filename = json.optString("filename")
                    if (!serverHealthy.get() && (uploadedClientIds.isNotEmpty() || filename.endsWith("_2.jpg"))) {
                        503 to "Temporary network error"
                    } else {
                        uploadedClientIds.add(clientId)
                        200 to """{"status":"success","url":"https://drive.google.com/uc?id=$clientId"}"""
                    }
                }
                "add", "edit" -> {
                    if (!serverHealthy.get()) {
                        503 to "Temporary network error"
                    } else if (sheet == "Galeri") {
                        val json = JSONObject(dataStr)
                        val rowId = targetId.ifBlank { json.optString("id") }
                        galeriRowsById[rowId] = json
                        200 to """{"status":"success","message":"Saved"}"""
                    } else {
                        200 to """{"status":"success","message":"Saved"}"""
                    }
                }
                else -> {
                    val galArr = JSONArray()
                    galeriRowsById.values.forEach { galArr.put(it) }
                    200 to JSONObject().apply {
                        put("status", "success")
                        put("version", 9)
                        put("driveAuthorized", true)
                        put("kas", JSONArray())
                        put("pengurus", JSONArray())
                        put("undangan", JSONArray())
                        put("galeri", galArr)
                        put("aspirasi", JSONArray())
                    }.toString()
                }
            }
        }) { mockUrl ->
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly(mockUrl)
            repo.setRole(UserRole.ADMIN_UTAMA)

            // Percobaan pertama: foto 1 berhasil masuk Drive, foto 2 gagal 503 -> masuk antrean
            val firstResult = repo.addGaleri(
                GaleriItem(
                    id = "GAL-DEDUP-99",
                    tanggal = "2026-11-29",
                    judul = "Rapat RT",
                    kategori = "Rapat",
                    keterangan = "Pembahasan program",
                    foto = "$photo1,$photo2",
                    petugas = "Adhit"
                )
            )
            assertTrue(firstResult.isQueuedForRetry)
            assertEquals(1, repo.pendingUploadCount.value)
            assertEquals("Only slot 1 should have uploaded so far", 1, uploadedClientIds.size)

            // Jaringan pulih -> kirim ulang dari antrean
            serverHealthy.set(true)
            val summary = repo.retryPendingUploadsNow()
            assertEquals(1, summary.succeededCount)
            assertEquals(0, summary.remainingCount)
            assertEquals(0, repo.pendingUploadCount.value)

            // Hanya foto ke-2 yang diunggah ulang; foto ke-1 TIDAK diunggah ulang!
            assertEquals(2, uploadedClientIds.size)
            assertEquals(1, galeriRowsById.size)
            val savedRow = galeriRowsById["GAL-DEDUP-99"]
            assertNotNull(savedRow)
            assertTrue(savedRow!!.optString("Foto_1").startsWith("=IMAGE(\"https://drive.google.com/uc?id="))
            assertTrue(savedRow.optString("Foto_2").startsWith("=IMAGE(\"https://drive.google.com/uc?id="))

            // Simulasi kirim ulang manual yang memanggil sendAction add lagi dengan ID yang sama -> tetap 1 baris (tidak duplikat)
            val svc = GoogleSheetsService()
            assertTrue(svc.sendAction(mockUrl, "add", "Galeri", "005011", savedRow, "GAL-DEDUP-99"))
            assertEquals(1, galeriRowsById.size)
        }
    }

    @Test
    fun aspirasiNetworkFailure_queuesAndRetriesCleanlyWithSameId() = runBlocking {
        val serverHealthy = AtomicBoolean(false)
        val aspirasiRowsById = linkedMapOf<String, JSONObject>()

        withLocalHttpServer({ _, uri, body ->
            val action = parseQueryParam(uri, "action").ifBlank { parseFormParam(body, "action") }
            val sheet = parseQueryParam(uri, "sheet").ifBlank { parseFormParam(body, "sheet") }
            val dataStr = parseQueryParam(uri, "data").ifBlank { parseFormParam(body, "data") }
            when (action) {
                "add" -> {
                    if (!serverHealthy.get()) {
                        503 to "Temporary network error"
                    } else {
                        val json = JSONObject(dataStr)
                        aspirasiRowsById[json.optString("id")] = json
                        200 to """{"status":"success","message":"Saved"}"""
                    }
                }
                else -> {
                    val aspArr = JSONArray()
                    aspirasiRowsById.values.forEach { aspArr.put(it) }
                    200 to JSONObject().apply {
                        put("status", "success")
                        put("version", 9)
                        put("driveAuthorized", true)
                        put("kas", JSONArray())
                        put("pengurus", JSONArray())
                        put("undangan", JSONArray())
                        put("galeri", JSONArray())
                        put("aspirasi", aspArr)
                    }.toString()
                }
            }
        }) { mockUrl ->
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly(mockUrl)
            val result = repo.submitAspirasiWarga(
                AspirasiItem(
                    id = "ASP-RETRY-1",
                    tanggal = "2026-11-29",
                    nama = "Pak Budi",
                    kategori = "Masukan/Saran",
                    pesan = "Perlu tambahan tempat sampah",
                    status = "Menunggu"
                )
            )
            assertTrue(result.localSaved)
            assertFalse(result.sheetSynced)
            assertTrue(result.isQueuedForRetry)
            assertEquals(1, repo.pendingUploadCount.value)

            serverHealthy.set(true)
            val summary = repo.retryPendingUploadsNow()
            assertEquals(1, summary.succeededCount)
            assertEquals(0, repo.pendingUploadCount.value)
            assertEquals(1, aspirasiRowsById.size)
            assertEquals("ASP-RETRY-1", aspirasiRowsById["ASP-RETRY-1"]?.optString("id"))
        }
    }

    @Test
    fun pendingUploadQueueBanner_displaysStatusAndTriggersOneClickRetry() {
        var clicked = 0
        composeRule.setContent {
            MyApplicationTheme {
                PendingUploadQueueBanner(
                    pendingCount = 2,
                    isRetrying = false,
                    onRetryClick = { clicked++ }
                )
            }
        }
        composeRule.onNodeWithTag("pending_upload_queue_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("retry_pending_uploads_button").assertIsDisplayed().performClick()
        assertEquals(1, clicked)
    }

    @Test
    fun pendingUploadQueueBanner_hiddenWhenQueueEmpty() {
        composeRule.setContent {
            MyApplicationTheme {
                PendingUploadQueueBanner(
                    pendingCount = 0,
                    isRetrying = false,
                    onRetryClick = {}
                )
            }
        }
        composeRule.onNodeWithTag("pending_upload_queue_banner").assertDoesNotExist()
    }
}
