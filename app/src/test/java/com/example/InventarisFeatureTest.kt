package com.example

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.data.model.InventarisItem
import com.example.data.model.UserRole
import com.example.data.repository.WargaRepository
import com.example.data.source.GoogleAppsScriptTemplate
import com.example.data.source.GoogleSheetsService
import com.example.ui.components.AppHeader
import com.example.ui.components.InventarisDialog
import com.example.ui.screens.BerandaScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.viewmodel.WargaViewModel
import com.example.util.XlsxImageFormulaExtractor
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InventarisFeatureTest {

    @get:Rule
    val composeRule = createComposeRule()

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
            val port = server.address.port
            block("http://127.0.0.1:$port/exec")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun appsScriptTemplate_containsInventarisSheetHandlersStartingAtRow5() {
        val code = GoogleAppsScriptTemplate.SCRIPT_CODE
        assertTrue(code.contains("INVENTARIS_HEADERS"))
        assertTrue(code.contains("ensureInventarisSheet"))
        assertTrue(code.contains("readInventarisSheet"))
        assertTrue(code.contains("addInventarisRow"))
        assertTrue(code.contains("updateInventarisRow"))
        assertTrue(code.contains("deleteInventarisRow"))
        assertTrue(code.contains("sheetName === \"Inventaris\""))
        assertTrue(code.contains("for (var i = 4; i < values.length; i++)"))
    }

    @Test
    fun googleSheetsService_parsesInventarisCsvAndJsonStartingRow5() {
        val service = GoogleSheetsService()
        val csv = """
            "DATA INVENTARIS RT.005/011 KEL. MULYAHARJA","",""
            "","",""
            "","",""
            "No","Keterangan","Jumlah"
            "1","Box Kontainer 5 Liter","1 Pcs"
            "2","Bangku Plastik","22 Pcs"
            "3","Meja Lipat, Besar","2 Unit"
            "","",""
        """.trimIndent()

        val parsedCsv = service.parseInventarisCsv(csv)
        assertEquals(3, parsedCsv.size)
        assertEquals(1, parsedCsv[0].no)
        assertEquals("Box Kontainer 5 Liter", parsedCsv[0].keterangan)
        assertEquals("1 Pcs", parsedCsv[0].jumlah)
        assertEquals(5, parsedCsv[0].rowNumber)

        assertEquals(3, parsedCsv[2].no)
        assertEquals("Meja Lipat, Besar", parsedCsv[2].keterangan)
        assertEquals("2 Unit", parsedCsv[2].jumlah)
        assertEquals(7, parsedCsv[2].rowNumber)

        val jsonStr = JSONObject().apply {
            put("status", "success")
            put(
                "inventaris",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("no", 1)
                        put("keterangan", "Tenda Terop")
                        put("jumlah", "1 Set")
                        put("rowNumber", 5)
                    })
                    put(JSONObject().apply {
                        put("no", 0)
                        put("keterangan", "")
                        put("jumlah", "")
                        put("rowNumber", 6)
                    })
                }
            )
        }.toString()

        val parsedJson = service.parseSheetResponse(jsonStr)
        assertNotNull(parsedJson.inventaris)
        assertEquals(1, parsedJson.inventaris?.size)
        assertEquals("Tenda Terop", parsedJson.inventaris?.first()?.keterangan)
    }

    @Test
    fun berandaScreen_replacesThreeActionCardsWithInventarisTableAndEnforcesRoles() {
        var currentRole by mutableStateOf(UserRole.WARGA)
        var addClickCount = 0
        var lastEditedItem: InventarisItem? = null

        val items = listOf(
            InventarisItem(no = 1, keterangan = "Box Kontainer 5 Liter", jumlah = "1 Pcs", rowNumber = 5),
            InventarisItem(no = 2, keterangan = "Bangku Plastik", jumlah = "22 Pcs", rowNumber = 6),
            InventarisItem(no = 3, keterangan = "Meja Lipat", jumlah = "3 Unit", rowNumber = 7),
            InventarisItem(no = 4, keterangan = "Speaker Portable", jumlah = "1 Unit", rowNumber = 8),
            InventarisItem(no = 5, keterangan = "Terpal Ukuran 4x6", jumlah = "2 Pcs", rowNumber = 9)
        )

        composeRule.setContent {
            MyApplicationTheme {
                BerandaScreen(
                    saldoKas = 1_550_000L,
                    totalMasuk = 4_525_000L,
                    totalKeluar = 2_975_000L,
                    upcomingUndangan = emptyList(),
                    recentAspirasi = emptyList(),
                    inventarisList = items,
                    syncStatusMessage = null,
                    userRole = currentRole,
                    onNavigateTab = {},
                    onOpenAspirasiDialog = {},
                    onOpenAddInventaris = { addClickCount++ },
                    onOpenEditInventaris = { lastEditedItem = it }
                )
            }
        }

        // Scroll outer Beranda LazyColumn so the Inventaris card is brought fully into the viewport
        composeRule.onNodeWithTag("beranda_lazy_column")
            .performScrollToNode(hasTestTag("beranda_inventaris_card"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("beranda_inventaris_card").assertIsDisplayed()
        composeRule.onNodeWithTag("inventaris_card_title").assertIsDisplayed()
        composeRule.onNodeWithText("DATA INVENTARIS RT.005/011").assertIsDisplayed()
        composeRule.onNodeWithTag("inventaris_table_header").assertIsDisplayed()
        composeRule.onNodeWithText("NO").assertIsDisplayed()
        composeRule.onNodeWithText("KETERANGAN").assertIsDisplayed()
        composeRule.onNodeWithText("JUMLAH").assertIsDisplayed()

        // Pastikan 3 kartu lama sudah dihapus total
        composeRule.onNodeWithTag("action_pengurus_button").assertDoesNotExist()
        composeRule.onNodeWithTag("action_undangan_button").assertDoesNotExist()
        composeRule.onNodeWithTag("action_aspirasi_button").assertDoesNotExist()

        // Mode Warga: hanya baca, tombol (+) tersembunyi, klik baris tidak membuka edit
        composeRule.onNodeWithTag("inventaris_add_button").assertDoesNotExist()
        composeRule.onNodeWithText("Box Kontainer 5 Liter").assertIsDisplayed()
        composeRule.onNodeWithTag("inventaris_row_1").performClick()
        assertEquals(null, lastEditedItem)

        // Scroll internal tabel untuk melihat baris ke-5 sambil header tetap tampil (sticky)
        composeRule.onNodeWithTag("inventaris_scroll_list").performScrollToIndex(4)
        composeRule.onNodeWithText("Terpal Ukuran 4x6").assertIsDisplayed()
        composeRule.onNodeWithTag("inventaris_table_header").assertIsDisplayed()

        // Mode Pengurus: tetap read-only (hanya Admin Induk yang dapat mengubah inventaris)
        composeRule.runOnUiThread { currentRole = UserRole.PENGURUS }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("inventaris_add_button").assertDoesNotExist()
        composeRule.onNodeWithTag("inventaris_scroll_list").performScrollToIndex(0)
        composeRule.onNodeWithTag("inventaris_row_1").performClick()
        assertEquals(null, lastEditedItem)

        // Mode Admin Induk: tombol (+) tampil dan baris bisa diklik untuk Edit/Hapus
        composeRule.runOnUiThread { currentRole = UserRole.ADMIN_UTAMA }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("beranda_lazy_column")
            .performScrollToNode(hasTestTag("beranda_inventaris_card"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("inventaris_add_button").assertIsDisplayed().performClick()
        assertEquals(1, addClickCount)

        composeRule.onNodeWithTag("inventaris_row_2").assertIsDisplayed().performClick()
        assertEquals("Bangku Plastik", lastEditedItem?.keterangan)
    }

    @Test
    fun inventarisDialog_validatesAndSubmitsAddEditDelete() {
        var editingItem by mutableStateOf<InventarisItem?>(null)
        var submittedKet = ""
        var submittedJumlah = ""
        var deletedItem: InventarisItem? = null

        composeRule.setContent {
            MyApplicationTheme {
                InventarisDialog(
                    item = editingItem,
                    nextNo = 3,
                    onDismiss = {},
                    onSubmit = { ket, jml ->
                        submittedKet = ket
                        submittedJumlah = jml
                    },
                    onDelete = { deletedItem = it }
                )
            }
        }

        composeRule.onNodeWithText("Tambah Data Inventaris").assertIsDisplayed()
        composeRule.onNodeWithText("No. Urut: #3").assertIsDisplayed()
        composeRule.onNodeWithTag("save_inventaris_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("inventaris_keterangan_input").performTextInput("Dispenser Air")
        composeRule.onNodeWithTag("inventaris_jumlah_input").performTextInput("1 Unit")
        composeRule.onNodeWithTag("save_inventaris_button").assertIsEnabled().performClick()
        assertEquals("Dispenser Air", submittedKet)
        assertEquals("1 Unit", submittedJumlah)

        // Mode Edit & Hapus
        composeRule.runOnUiThread {
            editingItem = InventarisItem(no = 2, keterangan = "Bangku Plastik", jumlah = "22 Pcs", rowNumber = 6)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Edit Data Inventaris").assertIsDisplayed()
        composeRule.onNodeWithTag("inventaris_jumlah_input").performTextClearance()
        composeRule.onNodeWithTag("inventaris_jumlah_input").performTextInput("25 Pcs")
        composeRule.onNodeWithTag("save_inventaris_button").performClick()
        assertEquals("Bangku Plastik", submittedKet)
        assertEquals("25 Pcs", submittedJumlah)

        composeRule.onNodeWithTag("delete_inventaris_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("confirm_delete_inventaris_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("Bangku Plastik", deletedItem?.keterangan)
    }

    @Test
    fun repository_enforcesAdminOnlyAndSyncsInventarisRealtime() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("warga_pending_uploads", Context.MODE_PRIVATE).edit().clear().commit()

        val remoteRows = CopyOnWriteArrayList<InventarisItem>().apply {
            add(InventarisItem(no = 1, keterangan = "Box Kontainer 5 Liter", jumlah = "1 Pcs", rowNumber = 5))
            add(InventarisItem(no = 2, keterangan = "Bangku Plastik", jumlah = "22 Pcs", rowNumber = 6))
        }
        val mutationCount = AtomicInteger(0)

        withLocalHttpServer({ _, uri, body ->
            fun parseParam(raw: String, key: String): String {
                val query = raw.substringAfter("?", raw)
                return query.split("&")
                    .mapNotNull {
                        val idx = it.indexOf("=")
                        if (idx <= 0) null
                        else URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                    }
                    .firstOrNull { it.first == key }?.second.orEmpty()
            }
            val action = parseParam(uri, "action").ifBlank { parseParam(body, "action") }
            val sheet = parseParam(uri, "sheet").ifBlank { parseParam(body, "sheet") }
            val dataStr = parseParam(uri, "data").ifBlank { parseParam(body, "data") }

            if (sheet == "Inventaris" && action.isNotBlank()) {
                mutationCount.incrementAndGet()
                val json = JSONObject(dataStr)
                when (action) {
                    "add" -> {
                        val nextNo = remoteRows.size + 1
                        remoteRows.add(
                            InventarisItem(
                                no = nextNo,
                                keterangan = json.optString("keterangan"),
                                jumlah = json.optString("jumlah"),
                                rowNumber = 4 + nextNo
                            )
                        )
                    }
                    "edit" -> {
                        val origNo = json.optInt("originalNo", json.optInt("no", 0))
                        val idx = remoteRows.indexOfFirst { it.no == origNo }
                        if (idx != -1) {
                            remoteRows[idx] = remoteRows[idx].copy(
                                keterangan = json.optString("keterangan"),
                                jumlah = json.optString("jumlah")
                            )
                        }
                    }
                    "delete" -> {
                        val origNo = json.optInt("originalNo", json.optInt("no", 0))
                        val remaining = remoteRows.filterNot { it.no == origNo }.mapIndexed { i, it ->
                            it.copy(no = i + 1, rowNumber = 5 + i)
                        }
                        remoteRows.clear()
                        remoteRows.addAll(remaining)
                    }
                }
                200 to """{"status":"success","message":"OK"}"""
            } else {
                val invArr = JSONArray()
                remoteRows.forEach {
                    invArr.put(JSONObject().apply {
                        put("no", it.no)
                        put("keterangan", it.keterangan)
                        put("jumlah", it.jumlah)
                        put("rowNumber", it.rowNumber)
                    })
                }
                200 to JSONObject().apply {
                    put("status", "success")
                    put("version", 9)
                    put("driveAuthorized", true)
                    put("kas", JSONArray())
                    put("pengurus", JSONArray())
                    put("undangan", JSONArray())
                    put("galeri", JSONArray())
                    put("aspirasi", JSONArray())
                    put("inventaris", invArr)
                }.toString()
            }
        }) { mockUrl ->
            val repo = WargaRepository(context)
            repo.updateSheetUrlOnly(mockUrl)
            repo.syncWithSheet(force = true)
            assertEquals(2, repo.inventarisList.value.size)

            // Warga & Pengurus ditolak melakukan tambah/ubah/hapus
            repo.setRole(UserRole.WARGA)
            val wargaAdd = repo.addInventaris("Tenda", "1 Unit")
            assertFalse(wargaAdd.localSaved)
            assertEquals(0, mutationCount.get())

            repo.setRole(UserRole.PENGURUS)
            val pengurusEdit = repo.updateInventaris(repo.inventarisList.value.first(), "Ubah", "9 Pcs")
            assertFalse(pengurusEdit.localSaved)
            assertEquals(0, mutationCount.get())

            // Admin Induk berhasil tambah, ubah, hapus & langsung tersinkron
            repo.setRole(UserRole.ADMIN_UTAMA)
            val addRes = repo.addInventaris("Pengeras Suara", "2 Unit")
            assertTrue(addRes.localSaved)
            assertTrue(addRes.sheetSynced)
            assertEquals(3, repo.inventarisList.value.size)
            assertEquals(3, repo.inventarisList.value.last().no)
            assertEquals("Pengeras Suara", repo.inventarisList.value.last().keterangan)

            val editRes = repo.updateInventaris(repo.inventarisList.value[1], "Bangku Plastik Kuat", "24 Pcs")
            assertTrue(editRes.sheetSynced)
            assertEquals("Bangku Plastik Kuat", repo.inventarisList.value[1].keterangan)
            assertEquals("24 Pcs", repo.inventarisList.value[1].jumlah)

            val delRes = repo.deleteInventaris(repo.inventarisList.value[0])
            assertTrue(delRes.sheetSynced)
            assertEquals(2, repo.inventarisList.value.size)
            assertEquals(1, repo.inventarisList.value[0].no)
            assertEquals("Bangku Plastik Kuat", repo.inventarisList.value[0].keterangan)
            assertEquals(2, repo.inventarisList.value[1].no)
            assertEquals("Pengeras Suara", repo.inventarisList.value[1].keterangan)
        }
    }

    @Test
    fun googleSheetsService_handlesCollapsedGvizCsvAndRejectsWrongTabCsv() {
        val service = GoogleSheetsService()

        // Kasus gviz memadatkan baris judul 1-3 + header baris 4 ke dalam 1 baris pertama
        val collapsedCsv = """
            "DATA INVENTARIS RT.005/011 No","Keterangan","Jumlah"
            "1","Box Kontainer 5 Liter","1 Pcs"
            "2","Bangku Plastik","22 Pcs"
        """.trimIndent()

        val collapsedResult = service.parseInventarisCsvStrict(collapsedCsv)
        assertNotNull(collapsedResult)
        assertEquals(2, collapsedResult?.size)
        assertEquals(1, collapsedResult?.get(0)?.no)
        assertEquals("Box Kontainer 5 Liter", collapsedResult?.get(0)?.keterangan)
        assertEquals("1 Pcs", collapsedResult?.get(0)?.jumlah)
        assertEquals(5, collapsedResult?.get(0)?.rowNumber)
        assertEquals(6, collapsedResult?.get(1)?.rowNumber)

        // Kasus gviz fallback diam-diam ke sheet Kas_RT (tab Inventaris tidak cocok) -> wajib ditolak (null)
        val kasCsv = """
            "id","tanggal","periode_bulan","kategori","keterangan","masuk","keluar","saldo","bukti_foto"
            "KAS-1","2026-11-01","2026-11","Iuran","Iuran Warga",100000,0,100000,""
        """.trimIndent()
        assertNull(service.parseInventarisCsvStrict(kasCsv))
    }

    @Test
    fun xlsxExtractor_readsInventarisRowsStrictlyFromRow5() {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun addEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            addEntry(
                "xl/workbook.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets>
                    <sheet name="Kas_RT" sheetId="1" r:id="rId1"/>
                    <sheet name="Inventaris" sheetId="2" r:id="rId2"/>
                  </sheets>
                </workbook>
                """.trimIndent()
            )
            addEntry(
                "xl/_rels/workbook.xml.rels",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <Relationships>
                  <Relationship Id="rId1" Target="worksheets/sheet1.xml"/>
                  <Relationship Id="rId2" Target="worksheets/sheet2.xml"/>
                </Relationships>
                """.trimIndent()
            )
            addEntry(
                "xl/sharedStrings.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <sst count="7" uniqueCount="7">
                  <si><t>DATA INVENTARIS RT.005/011</t></si>
                  <si><t>No</t></si>
                  <si><t>Keterangan</t></si>
                  <si><t>Jumlah</t></si>
                  <si><t>Box Kontainer 5 Liter</t></si>
                  <si><t>1 Pcs</t></si>
                  <si><t>Bangku Plastik</t></si>
                </sst>
                """.trimIndent()
            )
            addEntry(
                "xl/worksheets/sheet1.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet><sheetData/></worksheet>
                """.trimIndent()
            )
            addEntry(
                "xl/worksheets/sheet2.xml",
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <worksheet>
                  <sheetData>
                    <row r="1"><c r="A1" t="s"><v>0</v></c></row>
                    <row r="4">
                      <c r="A4" t="s"><v>1</v></c>
                      <c r="B4" t="s"><v>2</v></c>
                      <c r="C4" t="s"><v>3</v></c>
                    </row>
                    <row r="5">
                      <c r="A5"><v>1.0</v></c>
                      <c r="B5" t="s"><v>4</v></c>
                      <c r="C5" t="s"><v>5</v></c>
                    </row>
                    <row r="6">
                      <c r="A6"><v>2</v></c>
                      <c r="B6" t="s"><v>6</v></c>
                      <c r="C6" t="inlineStr"><is><t>22 Pcs</t></is></c>
                    </row>
                  </sheetData>
                </worksheet>
                """.trimIndent()
            )
        }

        val extracted = XlsxImageFormulaExtractor.extractWithInventaris(ByteArrayInputStream(baos.toByteArray()))
        val inv = extracted.inventarisRows
        assertNotNull(inv)
        assertEquals(2, inv?.size)
        assertEquals(1, inv?.get(0)?.no)
        assertEquals("Box Kontainer 5 Liter", inv?.get(0)?.keterangan)
        assertEquals("1 Pcs", inv?.get(0)?.jumlah)
        assertEquals(5, inv?.get(0)?.rowNumber)
        assertEquals(2, inv?.get(1)?.no)
        assertEquals("Bangku Plastik", inv?.get(1)?.keterangan)
        assertEquals("22 Pcs", inv?.get(1)?.jumlah)
        assertEquals(6, inv?.get(1)?.rowNumber)
    }

    @Test
    fun googleSheetsService_fetchesInventarisViaSheetQueryFallback() = runBlocking {
        withLocalHttpServer({ _, uri, _ ->
            if (uri.contains("sheet=Inventaris")) {
                200 to JSONObject().apply {
                    put("status", "success")
                    put("sheet", "Inventaris")
                    put(
                        "inventaris",
                        JSONArray().apply {
                            put(JSONObject().apply {
                                put("no", 1)
                                put("keterangan", "Tenda Terop")
                                put("jumlah", "1 Set")
                                put("rowNumber", 5)
                            })
                        }
                    )
                }.toString()
            } else {
                200 to """{"status":"success","kas":[]}"""
            }
        }) { mockUrl ->
            val service = GoogleSheetsService()
            val rows = service.fetchInventarisFromSheetQuery(mockUrl)
            assertNotNull(rows)
            assertEquals(1, rows?.size)
            assertEquals("Tenda Terop", rows?.first()?.keterangan)
            assertEquals("1 Set", rows?.first()?.jumlah)
            assertEquals(5, rows?.first()?.rowNumber)
        }
    }

    @Test
    fun freshInstall_usesPermanentEmbeddedWebAppUrlAndAdminSupportsBothSpreadsheetIds() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("warga_pending_uploads", Context.MODE_PRIVATE).edit().clear().commit()

        val repo = WargaRepository(context)
        assertEquals(UserRole.WARGA, repo.userRole.value)
        assertEquals(GoogleAppsScriptTemplate.EMBEDDED_WEB_APP_URL, repo.sheetUrl.value)
        assertTrue(repo.sheetUrl.value.contains("https://script.google.com/macros/s/"))

        val script = GoogleAppsScriptTemplate.SCRIPT_CODE
        assertTrue(script.contains(GoogleAppsScriptTemplate.TARGET_SPREADSHEET_ID))
        assertTrue(script.contains("1N_kod18u3HS86R1UAVfiqE1_hAUYiDLRz5eT02rluws"))
        assertTrue(script.contains("ALTERNATE_SPREADSHEET_ID"))
    }

    @Test
    fun viewModel_andUi_hideSpreadsheetSyncConfigFromWargaAndPengurus() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("aplikasi_warga_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("warga_pending_uploads", Context.MODE_PRIVATE).edit().clear().commit()

        val viewModel = WargaViewModel(app)
        val initialUrl = viewModel.sheetUrl.value
        assertEquals(GoogleAppsScriptTemplate.EMBEDDED_WEB_APP_URL, initialUrl)

        // Mode Warga: tidak bisa membuka dialog config ataupun mengubah URL
        assertEquals(UserRole.WARGA, viewModel.userRole.value)
        viewModel.openConfigDialog()
        assertFalse(viewModel.showConfigDialog.value)
        viewModel.saveSheetUrl("https://script.google.com/macros/s/FAKE_WARGA/exec")
        assertEquals(initialUrl, viewModel.sheetUrl.value)

        // Mode Pengurus: tetap tidak bisa membuka dialog config ataupun mengubah URL
        viewModel.repository.setRole(UserRole.PENGURUS)
        viewModel.openConfigDialog()
        assertFalse(viewModel.showConfigDialog.value)
        viewModel.saveSheetUrl("https://script.google.com/macros/s/FAKE_PENGURUS/exec")
        assertEquals(initialUrl, viewModel.sheetUrl.value)

        // Mode Admin Induk: berhak membuka dialog config & memperbarui URL
        viewModel.repository.setRole(UserRole.ADMIN_UTAMA)
        viewModel.openConfigDialog()
        assertTrue(viewModel.showConfigDialog.value)
        viewModel.dismissConfigDialog()
        assertFalse(viewModel.showConfigDialog.value)

        // Verifikasi UI menu header & status pill: tersembunyi di Warga & Pengurus, tampil di Admin Induk
        var uiRole by mutableStateOf(UserRole.WARGA)
        composeRule.setContent {
            MyApplicationTheme {
                AppHeader(
                    userRole = uiRole,
                    isSyncing = false,
                    onRoleClick = {},
                    onRefreshClick = {},
                    onOpenSettings = {},
                    onOpenChangePassword = {}
                )
            }
        }

        // Warga menu
        composeRule.onNodeWithTag("more_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("menu_sinkronisasi_sheets").assertDoesNotExist()
        composeRule.onNodeWithTag("menu_pemberitahuan_warga").assertIsDisplayed()

        // Pengurus menu
        composeRule.runOnUiThread { uiRole = UserRole.PENGURUS }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("menu_sinkronisasi_sheets").assertDoesNotExist()

        // Admin Induk menu
        composeRule.runOnUiThread { uiRole = UserRole.ADMIN_UTAMA }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("menu_sinkronisasi_sheets").assertIsDisplayed()
    }
}

