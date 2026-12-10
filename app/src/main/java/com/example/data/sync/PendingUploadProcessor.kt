package com.example.data.sync

import android.content.Context
import android.net.Uri
import com.example.data.model.AspirasiItem
import com.example.data.model.AspirasiSheetColumns
import com.example.data.model.GaleriItem
import com.example.data.model.GaleriSheetColumns
import com.example.data.model.InventarisItem
import com.example.data.model.KasItem
import com.example.data.model.PengurusItem
import com.example.data.model.UndanganItem
import com.example.data.source.GoogleSheetsService
import com.example.util.AspirasiReplyCodec
import com.example.util.GaleriMultiPhotoHelper
import com.example.util.PhotoStorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

data class PendingProcessSummary(
    val attemptedCount: Int = 0,
    val succeededCount: Int = 0,
    val remainingCount: Int = 0,
    val syncedGaleriItems: List<GaleriItem> = emptyList(),
    val syncedAspirasiItems: List<AspirasiItem> = emptyList(),
    val syncedKasItems: List<KasItem> = emptyList(),
    val syncedPengurusItems: List<PengurusItem> = emptyList(),
    val syncedUndanganItems: List<UndanganItem> = emptyList(),
    val updatedGaleriItems: List<GaleriItem> = emptyList(),
    val updatedAspirasiItems: List<AspirasiItem> = emptyList(),
    val updatedKasItems: List<KasItem> = emptyList(),
    val updatedPengurusItems: List<PengurusItem> = emptyList(),
    val updatedUndanganItems: List<UndanganItem> = emptyList(),
    val syncedInventarisItems: List<InventarisItem> = emptyList(),
    val updatedInventarisItems: List<InventarisItem> = emptyList(),
    val lastError: String? = null,
    val hadNetworkError: Boolean = false
)

/**
 * Pemroses antrean kirim ulang latar belakang (digunakan bersama oleh WargaRepository & BackgroundSyncWorker).
 * Menjamin kompresi otomatis (max 1200px, JPEG 78), progres parsial foto agar foto yang sudah masuk Drive
 * tidak diunggah ulang, serta upsert berbasis ID agar tidak pernah menimbulkan baris duplikat.
 */
object PendingUploadProcessor {
    private val processMutex = Mutex()

    suspend fun processDueTasks(
        context: Context,
        queue: PendingUploadQueue,
        sheetsService: GoogleSheetsService,
        sheetUrl: String,
        syncKey: String,
        forceImmediate: Boolean = false
    ): PendingProcessSummary = withContext(Dispatchers.IO) {
        processMutex.withLock {
            queue.reloadFromPrefs()
            val cleanUrl = sheetUrl.trim()
            val allPending = queue.getDueTasks(includeNotDue = true)
            if (cleanUrl.isBlank() || allPending.isEmpty()) {
                return@withLock PendingProcessSummary(remainingCount = allPending.size)
            }

            val online = GoogleSheetsService.isLocalTestUrl(cleanUrl) ||
                GoogleSheetsService.isDeviceOnline(context)
            if (!online) {
                return@withLock PendingProcessSummary(
                    remainingCount = allPending.size,
                    lastError = GoogleSheetsService.friendlyNetworkErrorMessage(),
                    hadNetworkError = true
                )
            }

            val dueTasks = queue.getDueTasks(
                nowMillis = System.currentTimeMillis(),
                includeNotDue = forceImmediate
            )
            if (dueTasks.isEmpty()) {
                return@withLock PendingProcessSummary(remainingCount = allPending.size)
            }

            var attempted = 0
            var succeeded = 0
            var hadNetworkError = false
            var lastError: String? = null

            val syncedGaleri = mutableListOf<GaleriItem>()
            val syncedAspirasi = mutableListOf<AspirasiItem>()
            val syncedKas = mutableListOf<KasItem>()
            val syncedPengurus = mutableListOf<PengurusItem>()
            val syncedUndangan = mutableListOf<UndanganItem>()
            val syncedInventaris = mutableListOf<InventarisItem>()

            val updatedGaleri = mutableListOf<GaleriItem>()
            val updatedAspirasi = mutableListOf<AspirasiItem>()
            val updatedKas = mutableListOf<KasItem>()
            val updatedPengurus = mutableListOf<PengurusItem>()
            val updatedUndangan = mutableListOf<UndanganItem>()
            val updatedInventaris = mutableListOf<InventarisItem>()

            for (task in dueTasks) {
                // Jika di tengah proses perangkat kehilangan koneksi, hentikan loop lebih cepat
                if (!GoogleSheetsService.isLocalTestUrl(cleanUrl) && !GoogleSheetsService.isDeviceOnline(context)) {
                    hadNetworkError = true
                    lastError = GoogleSheetsService.friendlyNetworkErrorMessage()
                    break
                }

                attempted++
                val clientIdsObj = try {
                    if (task.photoClientIdsJson.isBlank()) JSONObject() else JSONObject(task.photoClientIdsJson)
                } catch (_: Exception) {
                    JSONObject()
                }
                val payloadObj = try {
                    JSONObject(task.payloadJson)
                } catch (_: Exception) {
                    queue.remove(task.taskKey)
                    continue
                }

                when (task.entityType) {
                    PendingEntityType.GALERI -> {
                        val item = galeriFromJson(payloadObj)
                        val originalTanggal = payloadObj.optString("originalTanggal", "")
                        val preserveTanggal = payloadObj.optBoolean("preserveTanggal", false)
                        val appendPhotos = payloadObj.optBoolean("appendPhotos", false)

                        val (resolvedPhotos, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "galeri",
                            slots = item.fotoSlots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(foto = resolvedPhotos.joinToString(","))
                        if (changed) {
                            val newPayload = galeriToJson(
                                item = updatedItem,
                                originalTanggal = originalTanggal,
                                preserveTanggal = preserveTanggal,
                                appendPhotos = appendPhotos
                            )
                            queue.updatePayload(task.taskKey, newPayload.toString(), clientIdsObj.toString())
                        }
                        updatedGaleri.add(updatedItem)

                        if (allPhotosOk) {
                            val fixedSlots = GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                                resolvedPhotos,
                                forSheet = true,
                                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
                            )
                            val sheetJson = GaleriMultiPhotoHelper.buildCombinedRowPayload(
                                item = updatedItem,
                                sheetFormulas = fixedSlots,
                                originalTanggal = originalTanggal.ifBlank { updatedItem.tanggal },
                                preserveTanggal = preserveTanggal,
                                appendPhotos = appendPhotos
                            )
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                task.action,
                                "Galeri",
                                syncKey,
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedGaleri.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.ASPIRASI_ADD -> {
                        val item = aspirasiFromJson(payloadObj)
                        val (resolvedMasalah, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "aspirasi_masalah",
                            slots = item.fotoMasalahSlots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(fotoMasalah = resolvedMasalah.joinToString(","))
                        if (changed) {
                            queue.updatePayload(task.taskKey, aspirasiToJson(updatedItem).toString(), clientIdsObj.toString())
                        }
                        updatedAspirasi.add(updatedItem)

                        if (allPhotosOk) {
                            val sheetJson = buildAspirasiSheetPayload(updatedItem, useFallbackCodec = false)
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                "add",
                                "Aspirasi",
                                "",
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedAspirasi.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.ASPIRASI_RESPOND -> {
                        val item = aspirasiFromJson(payloadObj)
                        val (resolvedPengerjaan, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "aspirasi_solusi",
                            slots = item.fotoPengerjaanSlots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(fotoPengerjaan = resolvedPengerjaan.joinToString(","))
                        if (changed) {
                            queue.updatePayload(task.taskKey, aspirasiToJson(updatedItem).toString(), clientIdsObj.toString())
                        }
                        updatedAspirasi.add(updatedItem)

                        if (allPhotosOk) {
                            val sheetJson = buildAspirasiSheetPayload(updatedItem, useFallbackCodec = false)
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                "respond_aspirasi",
                                "Aspirasi",
                                syncKey,
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedAspirasi.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.KAS_RT -> {
                        val item = kasFromJson(payloadObj)
                        val slots = if (item.buktiFoto.isNotBlank()) listOf(item.buktiFoto) else emptyList()
                        val (resolvedPhotos, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "kas_bukti",
                            slots = slots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(buktiFoto = resolvedPhotos.firstOrNull().orEmpty())
                        if (changed) {
                            queue.updatePayload(task.taskKey, kasToJson(updatedItem, forSheet = false).toString(), clientIdsObj.toString())
                        }
                        updatedKas.add(updatedItem)

                        if (allPhotosOk) {
                            val sheetJson = kasToJson(updatedItem, forSheet = true)
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                task.action,
                                "Kas_RT",
                                syncKey,
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedKas.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.PENGURUS -> {
                        val item = pengurusFromJson(payloadObj)
                        val slots = if (item.foto.isNotBlank()) listOf(item.foto) else emptyList()
                        val (resolvedPhotos, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "pengurus",
                            slots = slots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(foto = resolvedPhotos.firstOrNull().orEmpty())
                        if (changed) {
                            queue.updatePayload(task.taskKey, pengurusToJson(updatedItem, forSheet = false).toString(), clientIdsObj.toString())
                        }
                        updatedPengurus.add(updatedItem)

                        if (allPhotosOk) {
                            val sheetJson = pengurusToJson(updatedItem, forSheet = true)
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                task.action,
                                "Pengurus",
                                syncKey,
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedPengurus.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.UNDANGAN -> {
                        val item = undanganFromJson(payloadObj)
                        val slots = if (item.foto.isNotBlank()) listOf(item.foto) else emptyList()
                        val (resolvedPhotos, allPhotosOk, changed) = uploadPhotoSlots(
                            context = context,
                            sheetsService = sheetsService,
                            sheetUrl = cleanUrl,
                            syncKey = syncKey,
                            taskKey = task.taskKey,
                            itemId = item.id,
                            filenamePrefix = "undangan_foto",
                            slots = slots,
                            clientIdsObj = clientIdsObj
                        )
                        val updatedItem = item.copy(foto = resolvedPhotos.firstOrNull().orEmpty())
                        if (changed) {
                            queue.updatePayload(task.taskKey, undanganToJson(updatedItem, forSheet = false).toString(), clientIdsObj.toString())
                        }
                        updatedUndangan.add(updatedItem)

                        if (allPhotosOk) {
                            val sheetJson = undanganToJson(updatedItem, forSheet = true)
                            val sent = sheetsService.sendAction(
                                cleanUrl,
                                task.action,
                                "Undangan",
                                syncKey,
                                sheetJson,
                                updatedItem.id
                            )
                            if (sent) {
                                queue.remove(task.taskKey)
                                syncedUndangan.add(updatedItem)
                                succeeded++
                            } else {
                                val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                                if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                                lastError = err
                                queue.markRetryFailure(task.taskKey, err)
                            }
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastDriveUploadWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }

                    PendingEntityType.INVENTARIS -> {
                        val item = inventarisFromJson(payloadObj)
                        val targetId = payloadObj.optString("targetId", "")
                            .ifBlank { if (item.rowNumber >= 5) "INV-R${item.rowNumber}" else item.no.toString() }
                        updatedInventaris.add(item)
                        val sent = sheetsService.sendAction(
                            cleanUrl,
                            task.action,
                            "Inventaris",
                            syncKey,
                            payloadObj,
                            targetId
                        )
                        if (sent) {
                            queue.remove(task.taskKey)
                            syncedInventaris.add(item)
                            succeeded++
                        } else {
                            val err = resolveTaskFailureMessage(context, cleanUrl, sheetsService)
                            if (sheetsService.lastActionWasNetworkError) hadNetworkError = true
                            lastError = err
                            queue.markRetryFailure(task.taskKey, err)
                        }
                    }
                }
            }

            PendingProcessSummary(
                attemptedCount = attempted,
                succeededCount = succeeded,
                remainingCount = queue.getDueTasks(includeNotDue = true).size,
                syncedGaleriItems = syncedGaleri,
                syncedAspirasiItems = syncedAspirasi,
                syncedKasItems = syncedKas,
                syncedPengurusItems = syncedPengurus,
                syncedUndanganItems = syncedUndangan,
                updatedGaleriItems = updatedGaleri,
                updatedAspirasiItems = updatedAspirasi,
                updatedKasItems = updatedKas,
                updatedPengurusItems = updatedPengurus,
                updatedUndanganItems = updatedUndangan,
                syncedInventarisItems = syncedInventaris,
                updatedInventarisItems = updatedInventaris,
                lastError = lastError,
                hadNetworkError = hadNetworkError
            )
        }
    }

    private suspend fun uploadPhotoSlots(
        context: Context,
        sheetsService: GoogleSheetsService,
        sheetUrl: String,
        syncKey: String,
        taskKey: String,
        itemId: String,
        filenamePrefix: String,
        slots: List<String>,
        clientIdsObj: JSONObject
    ): Triple<List<String>, Boolean, Boolean> {
        if (slots.isEmpty()) return Triple(emptyList(), true, false)
        val result = mutableListOf<String>()
        var allUploaded = true
        var changed = false

        for ((idx, raw) in slots.withIndex()) {
            val clean = PhotoStorageHelper.extractUrlFromFormula(raw)
            if (clean.isBlank()) continue
            if (PhotoStorageHelper.isPublicHttpUrl(clean)) {
                result.add(clean)
                continue
            }

            val persistentUri = PhotoStorageHelper.ensurePersistentUri(context, clean)
            val slotKey = "slot_$idx"
            val clientPhotoId = clientIdsObj.optString(slotKey, "").trim().ifBlank {
                PendingUploadQueue.buildDeterministicPhotoClientId(taskKey, itemId, idx, persistentUri).also {
                    clientIdsObj.put(slotKey, it)
                }
            }

            if (idx > 0) delay(120)

            val compressedBytes = PhotoStorageHelper.compressAndGetImageBytes(
                context = context,
                uriOrPath = persistentUri,
                maxDimension = PhotoStorageHelper.UPLOAD_MAX_WIDTH,
                quality = PhotoStorageHelper.UPLOAD_JPEG_QUALITY,
                maxBytes = PhotoStorageHelper.UPLOAD_MAX_PAYLOAD_BYTES
            )
            if (compressedBytes == null || compressedBytes.isEmpty()) {
                // Jika file lokal benar-benar terhapus permanen, lewati agar tidak menyumbat antrean selamanya
                if (persistentUri.startsWith("file://")) {
                    val path = runCatching { Uri.parse(persistentUri).path }.getOrNull()
                    if (path.isNullOrBlank() || !File(path).exists()) {
                        changed = true
                        continue
                    }
                }
                result.add(persistentUri)
                allUploaded = false
                continue
            }

            val filename = "${filenamePrefix}_${itemId}_${idx + 1}.jpg"
            val base64Data = "data:image/jpeg;base64," +
                android.util.Base64.encodeToString(compressedBytes, android.util.Base64.NO_WRAP)

            var uploadedUrl: String? = sheetsService.uploadPhotoToDrive(
                url = sheetUrl,
                password = syncKey,
                base64Data = base64Data,
                filename = filename,
                clientPhotoId = clientPhotoId
            )

            // Fallback ke cloud publik hanya jika perangkat online & error bukan gangguan jaringan
            if (uploadedUrl.isNullOrBlank() &&
                !sheetsService.lastDriveUploadWasNetworkError &&
                (GoogleSheetsService.isLocalTestUrl(sheetUrl) || GoogleSheetsService.isDeviceOnline(context))
            ) {
                uploadedUrl = sheetsService.uploadPhotoToPublicCloud(compressedBytes, filename)
            }

            if (!uploadedUrl.isNullOrBlank() && PhotoStorageHelper.isPublicHttpUrl(uploadedUrl)) {
                result.add(uploadedUrl)
                changed = true
            } else {
                result.add(persistentUri)
                allUploaded = false
            }
        }
        return Triple(result, allUploaded, changed)
    }

    private fun resolveTaskFailureMessage(
        context: Context,
        sheetUrl: String,
        sheetsService: GoogleSheetsService
    ): String {
        if (!GoogleSheetsService.isLocalTestUrl(sheetUrl) && !GoogleSheetsService.isDeviceOnline(context)) {
            return GoogleSheetsService.friendlyNetworkErrorMessage()
        }
        if (sheetsService.lastDriveUploadWasNetworkError || sheetsService.lastActionWasNetworkError) {
            return GoogleSheetsService.friendlyNetworkErrorMessage()
        }
        return sheetsService.lastActionError
            ?: sheetsService.lastDriveUploadError
            ?: GoogleSheetsService.friendlyNetworkErrorMessage()
    }

    fun buildAspirasiSheetPayload(
        item: AspirasiItem,
        useFallbackCodec: Boolean = false
    ): JSONObject {
        val masalahFormulas = item.fotoMasalahSlots
            .map { PhotoStorageHelper.formatAsImageFormula(it) }
            .filter { it.isNotBlank() }
        val pengerjaanFormulas = item.fotoPengerjaanSlots
            .map { PhotoStorageHelper.formatAsImageFormula(it) }
            .filter { it.isNotBlank() }
        val cleanTanggapan = AspirasiReplyCodec.stripMarker(item.tanggapanPengurus)
        val tanggapanPayload = if (useFallbackCodec && cleanTanggapan.isNotBlank()) {
            AspirasiReplyCodec.encodeIntoTanggapan(
                rawTanggapan = cleanTanggapan,
                penanggapNama = item.penanggapNama,
                penanggapPeran = item.penanggapPeran,
                waktuTanggapan = item.waktuTanggapan
            )
        } else {
            cleanTanggapan
        }
        return JSONObject().apply {
            put("id", item.id)
            put("tanggal", item.tanggal)
            put("nama", item.nama)
            put("kategori", item.kategori)
            put("pesan", item.pesan)
            put("fotoMasalah", masalahFormulas.getOrNull(0) ?: "")
            put("fotoMasalah1", masalahFormulas.getOrNull(0) ?: "")
            put("fotoMasalah2", masalahFormulas.getOrNull(1) ?: "")
            put("fotoMasalah3", masalahFormulas.getOrNull(2) ?: "")
            put("fotoMasalah4", masalahFormulas.getOrNull(3) ?: "")
            put("fotoMasalah5", masalahFormulas.getOrNull(4) ?: "")
            put("status", item.status.ifBlank { "Menunggu" })
            put("namaPengurus", item.penanggapNama)
            put("Nama_Pengurus", item.penanggapNama)
            put("penanggapNama", item.penanggapNama)
            put("tanggapanPengurus", tanggapanPayload)
            put("Tanggapan_pengurus", tanggapanPayload)
            put("fotoPengerjaan", pengerjaanFormulas.getOrNull(0) ?: "")
            put("fotoPengerjaan1", pengerjaanFormulas.getOrNull(0) ?: "")
            put("fotoPengerjaan2", pengerjaanFormulas.getOrNull(1) ?: "")
            put("fotoPengerjaan3", pengerjaanFormulas.getOrNull(2) ?: "")
            put("fotoPengerjaan4", pengerjaanFormulas.getOrNull(3) ?: "")
            put("fotoPengerjaan5", pengerjaanFormulas.getOrNull(4) ?: "")
        }
    }

    fun galeriToJson(
        item: GaleriItem,
        originalTanggal: String = "",
        preserveTanggal: Boolean = false,
        appendPhotos: Boolean = false
    ): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("tanggal", item.tanggal)
        put("judul", item.judul)
        put("kategori", item.kategori)
        put("keterangan", item.keterangan)
        put("foto", item.foto)
        put("petugas", item.petugas)
        put("originalTanggal", originalTanggal)
        put("preserveTanggal", preserveTanggal)
        put("appendPhotos", appendPhotos)
    }

    private fun galeriFromJson(obj: JSONObject): GaleriItem = GaleriItem(
        id = obj.optString("id"),
        tanggal = obj.optString("tanggal"),
        judul = obj.optString("judul"),
        kategori = obj.optString("kategori"),
        keterangan = obj.optString("keterangan"),
        foto = obj.optString("foto"),
        petugas = obj.optString("petugas")
    )

    fun aspirasiToJson(item: AspirasiItem): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("tanggal", item.tanggal)
        put("nama", item.nama)
        put("kategori", item.kategori)
        put("pesan", item.pesan)
        put("fotoMasalah", item.fotoMasalah)
        put("status", item.status)
        put("penanggapNama", item.penanggapNama)
        put("tanggapanPengurus", item.tanggapanPengurus)
        put("fotoPengerjaan", item.fotoPengerjaan)
        put("noRumah", item.noRumah)
        put("sembunyikanNama", item.sembunyikanNama)
        put("penanggapUsername", item.penanggapUsername)
        put("penanggapNamaAsli", item.penanggapNamaAsli)
        put("penanggapPeran", item.penanggapPeran)
        put("waktuTanggapan", item.waktuTanggapan)
    }

    private fun aspirasiFromJson(obj: JSONObject): AspirasiItem = AspirasiItem(
        id = obj.optString("id"),
        tanggal = obj.optString("tanggal"),
        nama = obj.optString("nama"),
        kategori = obj.optString("kategori", "Masukan/Saran"),
        pesan = obj.optString("pesan"),
        fotoMasalah = obj.optString("fotoMasalah"),
        status = obj.optString("status", "Menunggu"),
        penanggapNama = obj.optString("penanggapNama"),
        tanggapanPengurus = obj.optString("tanggapanPengurus"),
        fotoPengerjaan = obj.optString("fotoPengerjaan"),
        noRumah = obj.optString("noRumah"),
        sembunyikanNama = obj.optBoolean("sembunyikanNama", false),
        penanggapUsername = obj.optString("penanggapUsername"),
        penanggapNamaAsli = obj.optString("penanggapNamaAsli"),
        penanggapPeran = obj.optString("penanggapPeran"),
        waktuTanggapan = obj.optString("waktuTanggapan")
    )

    fun kasToJson(item: KasItem, forSheet: Boolean): JSONObject = JSONObject().apply {
        val fotoVal = if (forSheet) PhotoStorageHelper.formatAsImageFormula(item.buktiFoto) else item.buktiFoto
        put("id", item.id)
        put("tanggal", item.tanggal)
        put("periode_bulan", item.periodeBulan)
        put("periodeBulan", item.periodeBulan)
        put("kategori", item.kategori)
        put("keterangan", item.keterangan)
        put("masuk", item.masuk)
        put("keluar", item.keluar)
        put("saldo", item.effectiveSaldo)
        put("jumlah", item.effectiveSaldo)
        put("bukti_foto", fotoVal)
        put("buktiFoto", fotoVal)
    }

    private fun kasFromJson(obj: JSONObject): KasItem = KasItem(
        id = obj.optString("id"),
        tanggal = obj.optString("tanggal"),
        periodeBulan = obj.optString("periodeBulan").ifBlank { obj.optString("periode_bulan") },
        kategori = obj.optString("kategori"),
        keterangan = obj.optString("keterangan"),
        masuk = obj.optLong("masuk", 0L),
        keluar = obj.optLong("keluar", 0L),
        saldo = obj.optLong("saldo", 0L),
        jumlah = obj.optLong("jumlah", 0L),
        buktiFoto = obj.optString("buktiFoto").ifBlank { obj.optString("bukti_foto") }
    )

    fun pengurusToJson(item: PengurusItem, forSheet: Boolean): JSONObject = JSONObject().apply {
        put("id", item.id)
        put("jabatan", item.jabatan)
        put("nama", item.nama)
        put("noHp", item.noHp)
        put("alamat", item.alamat)
        put("masaBakti", item.masaBakti)
        put("foto", if (forSheet) PhotoStorageHelper.formatAsImageFormula(item.foto) else item.foto)
    }

    private fun pengurusFromJson(obj: JSONObject): PengurusItem = PengurusItem(
        id = obj.optString("id"),
        jabatan = obj.optString("jabatan"),
        nama = obj.optString("nama"),
        noHp = obj.optString("noHp"),
        alamat = obj.optString("alamat"),
        masaBakti = obj.optString("masaBakti"),
        foto = obj.optString("foto")
    )

    fun undanganToJson(item: UndanganItem, forSheet: Boolean): JSONObject = JSONObject().apply {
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
        put("foto", if (forSheet) PhotoStorageHelper.formatAsImageFormula(item.foto) else item.foto)
    }

    private fun undanganFromJson(obj: JSONObject): UndanganItem = UndanganItem(
        id = obj.optString("id"),
        judul = obj.optString("judul"),
        tanggal = obj.optString("tanggal"),
        waktu = obj.optString("waktu"),
        lokasi = obj.optString("lokasi"),
        keterangan = obj.optString("keterangan"),
        tipe = obj.optString("tipe", "Undangan"),
        pengingatMenit = obj.optInt("pengingatMenit", 0),
        pengingatAktif = obj.optBoolean("pengingatAktif", false),
        pengingatTargetMillis = obj.optLong("pengingatTargetMillis", 0L),
        pengingatActivatedMillis = obj.optLong("pengingatActivatedMillis", 0L),
        foto = obj.optString("foto")
    )

    fun inventarisToJson(
        item: InventarisItem,
        originalNo: Int = item.no,
        originalKeterangan: String = item.keterangan,
        targetId: String = ""
    ): JSONObject = JSONObject().apply {
        put("no", item.no)
        put("No", item.no)
        put("keterangan", item.keterangan)
        put("Keterangan", item.keterangan)
        put("jumlah", item.jumlah)
        put("Jumlah", item.jumlah)
        put("rowNumber", item.rowNumber)
        put("originalNo", originalNo)
        put("originalKeterangan", originalKeterangan)
        if (targetId.isNotBlank()) put("targetId", targetId)
    }

    private fun inventarisFromJson(obj: JSONObject): InventarisItem = InventarisItem(
        no = obj.optInt("no", obj.optInt("No", 0)),
        keterangan = obj.optString("keterangan", obj.optString("Keterangan", "")),
        jumlah = obj.optString("jumlah", obj.optString("Jumlah", "")),
        rowNumber = obj.optInt("rowNumber", 0)
    )
}
