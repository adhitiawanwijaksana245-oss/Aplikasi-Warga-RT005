package com.example

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.GaleriEntity
import com.example.data.model.GaleriItem
import com.example.data.model.GaleriSheetColumns
import com.example.data.model.UserRole
import com.example.data.repository.WargaRepository
import com.example.data.source.GoogleAppsScriptTemplate
import com.example.data.source.GoogleSheetsService
import com.example.data.sync.RoomFirestoreSyncManager
import com.example.ui.screens.BerandaScreen
import com.example.ui.screens.GaleriScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.util.GaleriMultiPhotoHelper
import com.example.util.SheetImageRows
import com.example.util.XlsxImageFormulaExtractor
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GaleriSheetStructureTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun appsScriptTemplate_definesExact16ColumnsForGaleriAtoPAndHeaderMapper() {
        val script = GoogleAppsScriptTemplate.SCRIPT_CODE
        val expectedHeaderBlock = """
            var GALERI_HEADERS = [
              "ID", "Tanggal", "Judul", "Kategori", "Keterangan",
              "Foto_1", "Foto_2", "Foto_3", "Foto_4", "Foto_5",
              "Foto_6", "Foto_7", "Foto_8", "Foto_9", "Foto_10",
              "Petugas"
            ];
        """.trimIndent()
        assertTrue(script.contains(expectedHeaderBlock))
        assertEquals(16, GaleriSheetColumns.HEADERS.size)
        assertEquals("ID", GaleriSheetColumns.HEADERS[GaleriSheetColumns.COL_ID])
        assertEquals("Foto_1", GaleriSheetColumns.HEADERS[GaleriSheetColumns.COL_FOTO_1])
        assertEquals("Foto_10", GaleriSheetColumns.HEADERS[GaleriSheetColumns.COL_FOTO_10])
        assertEquals("Petugas", GaleriSheetColumns.HEADERS[GaleriSheetColumns.COL_PETUGAS])
        assertTrue(script.contains("function migrateGaleriSheetLayout(sheet)"))
        assertTrue(script.contains("function convertGaleriObjToRow(sheet, d)"))
        assertTrue(script.contains("function normalizeGaleriPhotoSlots(d)"))
        assertTrue(script.contains("function toStrictPhotoFormula(val)"))
        assertTrue(script.contains("function upsertGaleriRow(sheet, data, targetId)"))
        assertTrue(script.contains("function updateGaleriRow(sheet, data, targetId)"))
        assertTrue(script.contains("function mergeGaleriRowSlotsWithAppend(existingSlots, incomingData)"))
        assertTrue(script.contains("function findGaleriTargetRowIndex(sheet, data, targetId)"))
    }

    @Test
    fun buildCombinedRowPayload_emitsFoto1ToFoto10AndPetugasWithExplicitHeaders() {
        val item = GaleriItem(
            id = "GAL-900",
            tanggal = "2026-11-17",
            judul = "Kerja Bakti RT 005",
            kategori = "Kebersihan",
            keterangan = "Pembersihan selokan bersama warga",
            petugas = "Seksi Dokumentasi"
        )
        val formulas = (1..10).map { "=IMAGE(\"https://drive.google.com/uc?id=g$it\")" }

        val json = GaleriMultiPhotoHelper.buildCombinedRowPayload(item, formulas)

        assertEquals("GAL-900", json.getString("id"))
        assertEquals("GAL-900", json.getString("ID"))
        assertEquals("Kerja Bakti RT 005", json.getString("Judul"))
        assertEquals("Kebersihan", json.getString("Kategori"))
        assertEquals("Pembersihan selokan bersama warga", json.getString("Keterangan"))
        assertEquals("=IMAGE(\"https://drive.google.com/uc?id=g1\")", json.getString("foto"))
        for (i in 1..10) {
            assertEquals("=IMAGE(\"https://drive.google.com/uc?id=g$i\")", json.getString("foto$i"))
            assertEquals("=IMAGE(\"https://drive.google.com/uc?id=g$i\")", json.getString("Foto_$i"))
        }
        assertEquals("Seksi Dokumentasi", json.getString("petugas"))
        assertEquals("Seksi Dokumentasi", json.getString("Petugas"))
    }

    @Test
    fun buildCombinedRowPayload_padsRemainingSlotsToTenAndRejectsTextLabels() {
        val item = GaleriItem(
            id = "GAL-901",
            tanggal = "2026-11-18",
            judul = "Rapat Warga",
            kategori = "Dokumentasi",
            keterangan = "Foto rapat awal bulan",
            petugas = "Pak Rudi"
        )
        // Simulasikan hanya 2 foto valid + label teks yang tidak boleh masuk ke kolom Foto_1..Foto_10
        val mixedInputs = listOf(
            "https://drive.google.com/uc?id=r1",
            "Panitia RT 005",
            "https://drive.google.com/uc?id=r2",
            "Pak Rudi"
        )

        val json = GaleriMultiPhotoHelper.buildCombinedRowPayload(item, mixedInputs)

        assertEquals("=IMAGE(\"https://drive.google.com/uc?id=r1\")", json.getString("Foto_1"))
        assertEquals("=IMAGE(\"https://drive.google.com/uc?id=r2\")", json.getString("Foto_2"))
        for (i in 3..10) {
            assertEquals("", json.getString("Foto_$i"))
            assertEquals("", json.getString("foto$i"))
        }
        assertEquals("Pak Rudi", json.getString("Petugas"))
        assertEquals("Rapat Warga", json.getString("Judul"))
    }

    @Test
    fun googleSheetsService_parses16ColumnGaleriResponseFoto1ToFoto10AndIgnoresStrayText() {
        val row = JSONObject().apply {
            put("ID", "GAL-888")
            put("Tanggal", "2026-11-17")
            put("Judul", "Posyandu Balita")
            put("Kategori", "Kesehatan")
            put("Keterangan", "Pemeriksaan rutin bulanan")
            for (i in 1..5) {
                put("Foto_$i", "=IMAGE(\"https://drive.google.com/uc?id=gal$i\")")
            }
            // Simulasikan teks nyasar di kolom Foto_6..Foto_10 harus diabaikan dari list foto
            put("Foto_6", "Panitia Posyandu")
            put("Foto_7", "")
            put("Petugas", "Bu RT 005")
        }
        val payload = JSONObject().apply {
            put("status", "success")
            put("version", 9)
            put("galeri", JSONArray().apply { put(row) })
        }

        val parsed = GoogleSheetsService().parseSheetResponse(payload.toString())
        val item = parsed.galeri?.singleOrNull()
        assertNotNull(item)
        assertEquals("GAL-888", item!!.id)
        assertEquals("2026-11-17", item.tanggal)
        assertEquals("Posyandu Balita", item.judul)
        assertEquals("Kesehatan", item.kategori)
        assertEquals("Pemeriksaan rutin bulanan", item.keterangan)
        assertEquals(
            (1..5).joinToString(",") { "https://drive.google.com/uc?id=gal$it" },
            item.foto
        )
        assertFalse(item.foto.contains("Panitia Posyandu"))
        assertEquals("Bu RT 005", item.petugas)
    }

    @Test
    fun addGaleri_capsMoreThanTenPhotosAndIncludesLimitNotice() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = WargaRepository(context)
        repo.updateSheetUrlOnly("") // Offline/local verification without external network call

        val twelvePhotos = (1..12).joinToString(",") { "https://iili.io/p$it.jpg" }
        val result = repo.addGaleri(
            GaleriItem(
                judul = "Jalan Sehat RT 005",
                tanggal = "2026-11-20",
                kategori = "Dokumentasi",
                keterangan = "Kegiatan jalan sehat warga",
                foto = twelvePhotos,
                petugas = "Karang Taruna"
            )
        )

        assertTrue(result.message.contains("Maksimal 10 foto per unggahan"))
        val saved = repo.galeriList.value.firstOrNull { it.judul == "Jalan Sehat RT 005" }
        assertNotNull(saved)
        val savedPhotos = saved!!.fotoSlots
        assertEquals(10, savedPhotos.size)
        assertEquals("https://iili.io/p1.jpg", savedPhotos.first())
        assertEquals("https://iili.io/p10.jpg", savedPhotos.last())
    }

    @Test
    fun xlsxExtractor_extractsExactColumnsFtoOInGaleriWithPetugasInP() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun addEntry(path: String, xml: String) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addEntry(
                "xl/workbook.xml",
                """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="Galeri" sheetId="1" r:id="rId1"/>
                  </sheets>
                </workbook>
                """.trimIndent()
            )
            addEntry(
                "xl/_rels/workbook.xml.rels",
                """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>
                """.trimIndent()
            )
            addEntry(
                "xl/sharedStrings.xml",
                """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <si><t>ID</t></si>
                  <si><t>Foto_1</t></si>
                  <si><t>Foto_10</t></si>
                  <si><t>Petugas</t></si>
                  <si><t>GAL-700</t></si>
                  <si><t>Pak Budi</t></si>
                </sst>
                """.trimIndent()
            )
            addEntry(
                "xl/worksheets/sheet1.xml",
                """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <sheetData>
                    <row r="1">
                      <c r="A1" t="s"><v>0</v></c>
                      <c r="F1" t="s"><v>1</v></c>
                      <c r="O1" t="s"><v>2</v></c>
                      <c r="P1" t="s"><v>3</v></c>
                    </row>
                    <row r="2">
                      <c r="A2" t="s"><v>4</v></c>
                      <c r="F2" t="str"><f>IMAGE(&quot;https://drive.google.com/uc?id=gf1&quot;)</f><v></v></c>
                      <c r="O2" t="str"><f>IMAGE(&quot;https://drive.google.com/uc?id=gf10&quot;)</f><v></v></c>
                      <c r="P2" t="s"><v>5</v></c>
                    </row>
                  </sheetData>
                </worksheet>
                """.trimIndent()
            )
        }

        val extracted = XlsxImageFormulaExtractor.extract(ByteArrayInputStream(baos.toByteArray()))
        val row = extracted["Galeri"]?.byRowId?.get("GAL-700")
        assertNotNull(row)
        assertEquals("https://drive.google.com/uc?id=gf1", row!!["Foto_1"])
        assertEquals("https://drive.google.com/uc?id=gf10", row["Foto_10"])
    }

    @Test
    fun roomGaleriDaoAndFirestoreMap_preserveExactColumnsAtoPAndOrderedFoto1To10() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val item = GaleriItem(
                id = "GAL-ROOM-1",
                tanggal = "2026-11-22",
                judul = "Kerja Bakti Blok B",
                kategori = "Kebersihan",
                keterangan = "Pembersihan taman dan selokan",
                foto = (1..7).joinToString(",") { "https://drive.google.com/uc?id=room$it" },
                petugas = "Pak Hendra"
            )
            val entity = GaleriEntity.fromGaleriItem(item)
            db.galeriDao().insertGaleri(entity)

            val loaded = db.galeriDao().getAllGaleriList().single()
            assertEquals("GAL-ROOM-1", loaded.id)
            assertEquals("https://drive.google.com/uc?id=room1", loaded.foto1)
            assertEquals("https://drive.google.com/uc?id=room7", loaded.foto7)
            assertEquals("", loaded.foto8)
            assertEquals("", loaded.foto10)
            assertEquals("Pak Hendra", loaded.petugas)

            val roundTrip = loaded.toGaleriItem()
            assertEquals((1..7).map { "https://drive.google.com/uc?id=room$it" }, roundTrip.fotoSlots)
            assertEquals("Pak Hendra", roundTrip.petugas)

            val syncManager = RoomFirestoreSyncManager(context, db, syncScope)
            val fsMap = syncManager.buildGaleriFirestoreMap(item)
            assertEquals("GAL-ROOM-1", fsMap["ID"])
            assertEquals("2026-11-22", fsMap["Tanggal"])
            assertEquals("Kerja Bakti Blok B", fsMap["Judul"])
            assertEquals("Kebersihan", fsMap["Kategori"])
            assertEquals("Pembersihan taman dan selokan", fsMap["Keterangan"])
            for (i in 1..7) {
                assertEquals("https://drive.google.com/uc?id=room$i", fsMap["Foto_$i"])
            }
            for (i in 8..10) {
                assertEquals("", fsMap["Foto_$i"])
            }
            assertEquals("Pak Hendra", fsMap["Petugas"])
        } finally {
            syncScope.cancel()
            db.close()
        }
    }

    @Test
    fun googleSheetsService_mixedJsonAndXlsxCellImagePreservesExactSlotOrder1To10() {
        val row = JSONObject().apply {
            put("ID", "GAL-MIX-1")
            put("Tanggal", "2026-11-23")
            put("Judul", "Senam Pagi Warga")
            put("Kategori", "Olahraga")
            put("Keterangan", "Foto campuran URL biasa dan CellImage")
            put("Foto_1", "=IMAGE(\"https://drive.google.com/uc?id=slot1\")")
            put("Foto_2", JSONObject().put("valueType", "CellImage")) // unreadable di JSON -> diambil dari XLSX
            put("Foto_3", "https://drive.google.com/uc?id=slot3")
            put("Foto_4", JSONObject().put("valueType", "CellImage"))
            put("Foto_5", "https://drive.google.com/uc?id=slot5")
            put("Petugas", "Ibu Rina")
        }
        val payload = JSONObject().apply {
            put("status", "success")
            put("version", 9)
            put("galeri", JSONArray().apply { put(row) })
        }

        val service = GoogleSheetsService()
        val parsed = service.parseSheetResponse(payload.toString())
        assertTrue(parsed.hasUnreadableImageFormula)

        val xlsxMap = mapOf(
            "Galeri" to SheetImageRows(
                byRowId = mapOf(
                    "GAL-MIX-1" to mapOf(
                        "Foto_2" to "https://drive.google.com/uc?id=slot2",
                        "Foto_4" to "https://drive.google.com/uc?id=slot4",
                        "Foto_6" to "https://drive.google.com/uc?id=slot6"
                    )
                )
            )
        )

        val hydrated = service.hydrateParsedFromXlsxMap(parsed, xlsxMap)
        val item = hydrated.galeri?.singleOrNull()
        assertNotNull(item)
        assertEquals(
            (1..6).map { "https://drive.google.com/uc?id=slot$it" },
            item!!.fotoSlots
        )
        assertEquals("Ibu Rina", item.petugas)
    }

    @Test
    fun addGaleriAndSyncWithSheet_persistsPetugasFallbackCapsTenSlotsAndHydratesRoom() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = AppDatabase.getDatabase(context)
        db.galeriDao().clearAllGaleri()

        val remoteRow = JSONObject().apply {
            put("ID", "GAL-REMOTE-1")
            put("Tanggal", "2026-11-24")
            put("Judul", "Posyandu Lansia")
            put("Kategori", "Kesehatan")
            put("Keterangan", "Cek tekanan darah rutin")
            for (i in 1..4) {
                put("Foto_$i", "=IMAGE(\"https://drive.google.com/uc?id=rem$i\")")
            }
            put("Petugas", "Kader Posyandu")
        }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/exec") { exchange ->
            val responseJson = JSONObject().apply {
                put("status", "success")
                put("version", 9)
                put("supportsImageFormula", true)
                put("supportsDriveUpload", true)
                put("driveAuthorized", true)
                put("maxGaleriPhotos", 10)
                put("kas", JSONArray())
                put("pengurus", JSONArray())
                put("undangan", JSONArray())
                put("aspirasi", JSONArray())
                put("galeri", JSONArray().apply { put(remoteRow) })
            }.toString()
            val bytes = responseJson.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE)
                .edit().clear().commit()
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly("http://127.0.0.1:1/exec")

            // Simpan lokal dengan petugas kosong -> harus memakai fallback "Seksi Dokumentasi" dan membatasi ke 10 foto
            val elevenPhotos = (1..11).joinToString(",") { "https://iili.io/local$it.jpg" }
            repo.addGaleri(
                GaleriItem(
                    id = "GAL-LOCAL-1",
                    judul = "Bazar UMKM",
                    tanggal = "2026-11-25",
                    kategori = "Ekonomi",
                    keterangan = "Stand warga RT 005",
                    foto = elevenPhotos,
                    petugas = ""
                )
            )
            val savedLocal = repo.galeriList.value.firstOrNull { it.id == "GAL-LOCAL-1" }
            assertNotNull(savedLocal)
            assertEquals(10, savedLocal!!.fotoSlots.size)
            assertEquals("Seksi Dokumentasi", savedLocal.petugas)

            // Sync dengan sheet -> data sheet ter-hydrate dengan Petugas & terpersist di Room
            val port = server.address.port
            repo.updateSheetUrlOnly("http://127.0.0.1:$port/exec")
            val syncResult = repo.syncWithSheet(force = true)
            assertTrue(syncResult.isSuccess)

            val syncedRemote = repo.galeriList.value.firstOrNull { it.id == "GAL-REMOTE-1" }
            assertNotNull(syncedRemote)
            assertEquals("Kader Posyandu", syncedRemote!!.petugas)
            assertEquals((1..4).map { "https://drive.google.com/uc?id=rem$it" }, syncedRemote.fotoSlots)

            val roomRow = db.galeriDao().getAllGaleriList().firstOrNull { it.id == "GAL-REMOTE-1" }
            assertNotNull(roomRow)
            assertEquals("Kader Posyandu", roomRow!!.petugas)
            assertEquals("https://drive.google.com/uc?id=rem4", roomRow.foto4)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun berandaAndGaleriSyncBanners_areVisibleOnlyInAdminUtamaModeAndHiddenForWargaAndPengurus() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempPhoto = File(context.filesDir, "banner_test_photo.jpg").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        }
        var currentRole by mutableStateOf(UserRole.WARGA)
        var showGaleri by mutableStateOf(false)
        val localGaleriItem = GaleriItem(
            id = "GAL-UI-1",
            tanggal = "2026-11-25",
            judul = "Kerja Bakti UI",
            kategori = "Dokumentasi",
            keterangan = "Foto lokal untuk uji banner",
            foto = Uri.fromFile(tempPhoto).toString(),
            petugas = "Admin RT"
        )

        try {
            composeRule.setContent {
                MyApplicationTheme {
                    if (!showGaleri) {
                        BerandaScreen(
                            saldoKas = 1_000_000L,
                            totalMasuk = 1_500_000L,
                            totalKeluar = 500_000L,
                            upcomingUndangan = emptyList(),
                            recentAspirasi = emptyList(),
                            syncStatusMessage = "⚠️ Apps Script di URL ini masih v2",
                            userRole = currentRole,
                            onNavigateTab = {},
                            onOpenAspirasiDialog = {}
                        )
                    } else {
                        GaleriScreen(
                            galeriList = listOf(localGaleriItem),
                            userRole = currentRole,
                            needsScriptUpdate = true,
                            onAddGaleriClick = {},
                            onDeleteGaleriClick = {}
                        )
                    }
                }
            }

            // Mode Warga: seluruh status sinkronisasi awal / script update / local photo banner tersembunyi
            composeRule.runOnUiThread { currentRole = UserRole.WARGA; showGaleri = false }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("beranda_sync_status_pill").assertDoesNotExist()
            composeRule.runOnUiThread { showGaleri = true }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("galeri_script_update_banner").assertDoesNotExist()
            composeRule.onNodeWithTag("galeri_local_photo_banner").assertDoesNotExist()

            // Mode Pengurus: seluruh banner sinkronisasi & update script tetap tersembunyi
            composeRule.runOnUiThread { currentRole = UserRole.PENGURUS; showGaleri = false }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("beranda_sync_status_pill").assertDoesNotExist()
            composeRule.runOnUiThread { showGaleri = true }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("galeri_script_update_banner").assertDoesNotExist()
            composeRule.onNodeWithTag("galeri_local_photo_banner").assertDoesNotExist()

            // Mode Admin Induk: status sinkronisasi & banner diagnostik tampil
            composeRule.runOnUiThread { currentRole = UserRole.ADMIN_UTAMA; showGaleri = false }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("beranda_sync_status_pill").assertIsDisplayed()
            composeRule.runOnUiThread { showGaleri = true }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("galeri_script_update_banner").assertIsDisplayed()
            composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("galeri_local_photo_banner"))
            composeRule.onNodeWithTag("galeri_local_photo_banner").assertIsDisplayed()
        } finally {
            tempPhoto.delete()
        }
    }

    private fun parseUrlEncodedParams(encoded: String?): Map<String, String> {
        if (encoded.isNullOrBlank()) return emptyMap()
        return encoded.split("&").mapNotNull { pair ->
            val idx = pair.indexOf("=")
            if (idx > 0) {
                URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            } else null
        }.toMap()
    }

    @Test
    fun uploadLessThanTenPhotos_sendsSingleRowWithoutSplittingAndLeavesRemainingSlotsEmpty() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val db = AppDatabase.getDatabase(context)
        db.galeriDao().clearAllGaleri()

        val capturedActions = mutableListOf<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/exec") { exchange ->
            val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val queryParams = parseUrlEncodedParams(exchange.requestURI.rawQuery)
            val bodyParams = if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                parseUrlEncodedParams(body)
            } else {
                emptyMap()
            }
            val mergedParams = queryParams + bodyParams
            if (!mergedParams["action"].isNullOrBlank()) {
                capturedActions.add(mergedParams)
            }
            val resp = JSONObject().apply {
                put("status", "success")
                put("version", 9)
                put("supportsImageFormula", true)
                put("supportsDriveUpload", true)
                put("driveAuthorized", true)
                put("maxGaleriPhotos", 10)
                put("kas", JSONArray())
                put("pengurus", JSONArray())
                put("undangan", JSONArray())
                put("aspirasi", JSONArray())
                put("galeri", JSONArray())
            }.toString().toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly("http://127.0.0.1:${server.address.port}/exec")

            val threePhotos = (1..3).joinToString(",") { "https://iili.io/less$it.jpg" }
            val result = repo.addGaleri(
                GaleriItem(
                    id = "",
                    tanggal = "2026-11-26",
                    judul = "Fogging RT 005",
                    kategori = "Kesehatan",
                    keterangan = "Unggah 3 foto saja",
                    foto = threePhotos,
                    petugas = "Pak Anton"
                )
            )

            assertTrue(result.sheetSynced)
            // Harus mengirim tepat 1 permintaan add untuk Galeri (tidak membuat baris baru/pecah baris untuk < 10 foto)
            val galeriAdds = capturedActions.filter { it["sheet"] == "Galeri" && it["action"] == "add" }
            assertEquals(1, galeriAdds.size)
            val dataJson = JSONObject(galeriAdds.single()["data"]!!)
            assertEquals("2026-11-26", dataJson.getString("Tanggal"))
            assertEquals("=IMAGE(\"https://iili.io/less1.jpg\")", dataJson.getString("Foto_1"))
            assertEquals("=IMAGE(\"https://iili.io/less2.jpg\")", dataJson.getString("Foto_2"))
            assertEquals("=IMAGE(\"https://iili.io/less3.jpg\")", dataJson.getString("Foto_3"))
            for (slot in 4..10) {
                assertEquals("", dataJson.getString("Foto_$slot"))
            }
            assertEquals("Pak Anton", dataJson.getString("Petugas"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun editAndFollowUpPhotos_updateSameRowAndPreserveOriginalDateAndExistingSlots() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val db = AppDatabase.getDatabase(context)
        db.galeriDao().clearAllGaleri()

        val capturedActions = mutableListOf<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/exec") { exchange ->
            val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val queryParams = parseUrlEncodedParams(exchange.requestURI.rawQuery)
            val bodyParams = if (exchange.requestMethod.equals("POST", ignoreCase = true)) {
                parseUrlEncodedParams(body)
            } else {
                emptyMap()
            }
            val mergedParams = queryParams + bodyParams
            if (!mergedParams["action"].isNullOrBlank()) {
                capturedActions.add(mergedParams)
            }
            val resp = JSONObject().apply {
                put("status", "success")
                put("version", 9)
                put("supportsImageFormula", true)
                put("supportsDriveUpload", true)
                put("driveAuthorized", true)
                put("maxGaleriPhotos", 10)
                put("kas", JSONArray())
                put("pengurus", JSONArray())
                put("undangan", JSONArray())
                put("aspirasi", JSONArray())
                put("galeri", JSONArray())
            }.toString().toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly("http://127.0.0.1:${server.address.port}/exec")

            // 1. Entri awal dengan 2 foto pada tanggal asli 2026-11-10
            val initialItem = GaleriItem(
                id = "GAL-EDIT-1",
                tanggal = "2026-11-10",
                judul = "Kerja Bakti Awal",
                kategori = "Dokumentasi",
                keterangan = "Gelombang pertama",
                foto = "https://iili.io/init1.jpg,https://iili.io/init2.jpg",
                petugas = "Pak Budi"
            )
            // Simulasikan entri awal tersimpan lebih dulu (via addGaleri atau Room)
            db.galeriDao().insertGaleri(GaleriEntity.fromGaleriItem(initialItem))
            // Sinkronkan state repository dengan mengedit langsung entri ber-ID tetap
            repo.addGaleri(
                initialItem.copy(
                    tanggal = "2026-11-10",
                    judul = "Kerja Bakti Awal (Revisi)",
                    foto = "https://iili.io/init1.jpg,https://iili.io/init2_replaced.jpg"
                )
            )

            // 2. Tambahkan 2 foto susulan ke entri yang sama
            val followUpResult = repo.addGaleriFollowUpPhotos(
                galeriId = "GAL-EDIT-1",
                followUpPhotosRaw = listOf("https://iili.io/susulan3.jpg", "https://iili.io/susulan4.jpg"),
                petugasOverride = "Pak Budi"
            )
            assertTrue(followUpResult.localSaved)
            assertTrue(followUpResult.sheetSynced)

            // Tidak boleh ada duplikat baris dengan ID yang sama
            val matchingCards = repo.galeriList.value.filter { it.id == "GAL-EDIT-1" }
            assertEquals(1, matchingCards.size)
            val finalCard = matchingCards.single()
            assertEquals("2026-11-10", finalCard.tanggal)
            assertEquals(
                listOf(
                    "https://iili.io/init1.jpg",
                    "https://iili.io/init2_replaced.jpg",
                    "https://iili.io/susulan3.jpg",
                    "https://iili.io/susulan4.jpg"
                ),
                finalCard.fotoSlots
            )
            assertEquals("Pak Budi", finalCard.petugas)

            // Pastikan permintaan edit terakhir adalah action=edit dengan targetId=GAL-EDIT-1, appendPhotos=true, preserveTanggal=true
            val followUpPost = capturedActions.last { it["sheet"] == "Galeri" && it["action"] == "edit" }
            assertEquals("edit", followUpPost["action"])
            assertEquals("Galeri", followUpPost["sheet"])
            assertEquals("GAL-EDIT-1", followUpPost["targetId"])
            val payload = JSONObject(followUpPost["data"]!!)
            assertEquals("GAL-EDIT-1", payload.getString("ID"))
            assertEquals("2026-11-10", payload.getString("Tanggal"))
            assertTrue(payload.getBoolean("preserveTanggal"))
            assertTrue(payload.getBoolean("appendPhotos"))
            assertEquals("=IMAGE(\"https://iili.io/init1.jpg\")", payload.getString("Foto_1"))
            assertEquals("=IMAGE(\"https://iili.io/init2_replaced.jpg\")", payload.getString("Foto_2"))
            assertEquals("=IMAGE(\"https://iili.io/susulan3.jpg\")", payload.getString("Foto_3"))
            assertEquals("=IMAGE(\"https://iili.io/susulan4.jpg\")", payload.getString("Foto_4"))
            for (slot in 5..10) {
                assertEquals("", payload.getString("Foto_$slot"))
            }
            assertEquals("Pak Budi", payload.getString("Petugas"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun galeriScreen_showsFollowUpPhotoButtonOnlyWhenAuthorityAndSlotsBelowTen() {
        var currentRole by mutableStateOf(UserRole.WARGA)
        val itemWithThreePhotos = GaleriItem(
            id = "GAL-SLOT-3",
            tanggal = "2026-11-26",
            judul = "Ronda Malam",
            kategori = "Keamanan",
            keterangan = "3 foto awal",
            foto = (1..3).joinToString(",") { "https://iili.io/r$it.jpg" },
            petugas = "Seksi Keamanan"
        )
        val itemWithTenPhotos = GaleriItem(
            id = "GAL-SLOT-10",
            tanggal = "2026-11-26",
            judul = "Lomba 17an",
            kategori = "Dokumentasi",
            keterangan = "10 foto penuh",
            foto = (1..10).joinToString(",") { "https://iili.io/full$it.jpg" },
            petugas = "Karang Taruna"
        )

        composeRule.setContent {
            MyApplicationTheme {
                GaleriScreen(
                    galeriList = listOf(itemWithThreePhotos, itemWithTenPhotos),
                    userRole = currentRole,
                    onAddGaleriClick = {},
                    onDeleteGaleriClick = {}
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_followup_photo_GAL-SLOT-3").assertDoesNotExist()
        composeRule.onNodeWithTag("add_followup_photo_GAL-SLOT-10").assertDoesNotExist()

        composeRule.runOnUiThread { currentRole = UserRole.PENGURUS }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_followup_photo_GAL-SLOT-3").assertIsDisplayed()
        composeRule.onNodeWithTag("add_followup_photo_GAL-SLOT-10").assertDoesNotExist()
    }

    @Test
    fun galeriScreen_showsRedAddPhotoButtonForPengurusAndAdminAndHidesFab() {
        var currentRole by mutableStateOf(UserRole.WARGA)
        var addClicked = 0

        composeRule.setContent {
            MyApplicationTheme {
                GaleriScreen(
                    galeriList = emptyList(),
                    userRole = currentRole,
                    onAddGaleriClick = { addClicked++ },
                    onDeleteGaleriClick = {}
                )
            }
        }

        // Mode Warga: tombol tambah foto & FAB disembunyikan
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_galeri_fab").assertDoesNotExist()
        composeRule.onNodeWithTag("add_galeri_button").assertDoesNotExist()

        // Mode Pengurus: FAB disembunyikan, tombol merah '+ Tambah Foto' tampil & aktif
        composeRule.runOnUiThread { currentRole = UserRole.PENGURUS }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_galeri_fab").assertDoesNotExist()
        composeRule.onNodeWithTag("add_galeri_button").assertIsDisplayed()

        // Mode Admin: FAB disembunyikan, tombol merah '+ Tambah Foto' tampil & aktif
        composeRule.runOnUiThread { currentRole = UserRole.ADMIN_UTAMA }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("add_galeri_fab").assertDoesNotExist()
        composeRule.onNodeWithTag("add_galeri_button").assertIsDisplayed().performClick()
        assertEquals(1, addClicked)
    }
}
