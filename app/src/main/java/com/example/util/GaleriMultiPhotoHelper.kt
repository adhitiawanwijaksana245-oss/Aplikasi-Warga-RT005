package com.example.util

import com.example.data.model.GaleriItem
import com.example.data.model.GaleriSheetColumns
import org.json.JSONObject

data class GaleriSheetRowPayload(
    val rowId: String,
    val baseId: String,
    val partIndex: Int,
    val formula: String,
    val json: JSONObject
)

data class GaleriPhotoLimitResult(
    val photos: List<String>,
    val wasTrimmed: Boolean,
    val originalCount: Int,
    val noticeMessage: String?
)

data class GaleriFollowUpMergeResult(
    val slots: List<String>,
    val mergedPhotos: List<String>,
    val addedCount: Int,
    val wasTrimmed: Boolean,
    val noticeMessage: String?
)

object GaleriMultiPhotoHelper {
    const val MAX_PHOTOS_PER_UPLOAD = GaleriSheetColumns.MAX_PHOTO_SLOTS
    private val SUFFIX_ID_REGEX = Regex("""^(GAL-[^_]+)_(\d+)$""")
    private val PART_JUDUL_REGEX = Regex("""\s*\(Foto\s+\d+\s*/\s*\d+\)\s*$""", RegexOption.IGNORE_CASE)

    /**
     * Mengambil ID induk dari ID baris Galeri (mis. "GAL-12345_2" -> "GAL-12345").
     */
    fun baseGaleriId(rowId: String): String {
        val trimmed = rowId.trim()
        val match = SUFFIX_ID_REGEX.matchEntire(trimmed)
        return match?.groupValues?.get(1) ?: trimmed
    }

    /**
     * Mengambil urutan foto (1 untuk induk, 2..10 untuk baris tambahan _2.._10).
     */
    fun partIndex(rowId: String): Int {
        val trimmed = rowId.trim()
        val match = SUFFIX_ID_REGEX.matchEntire(trimmed)
        return match?.groupValues?.get(2)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
    }

    /**
     * Menghapus label otomatis " (Foto X/Y)" dari judul saat digabungkan ke 1 kartu aplikasi.
     */
    fun stripPhotoSuffix(judul: String): String {
        return judul.replace(PART_JUDUL_REGEX, "").trim()
    }

    /**
     * Memastikan hanya referensi foto valid yang diterima dan membatasi maksimal 10 foto per unggahan.
     */
    fun enforceMaxPhotos(
        rawPhotos: List<String>,
        maxPhotos: Int = MAX_PHOTOS_PER_UPLOAD
    ): GaleriPhotoLimitResult {
        val safeMax = maxPhotos.coerceIn(1, MAX_PHOTOS_PER_UPLOAD)
        val validUnique = rawPhotos
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { GaleriSheetColumns.isValidPhotoValue(it) }
            .distinct()
        val wasTrimmed = validUnique.size > safeMax
        val limited = validUnique.take(safeMax)
        val notice = if (wasTrimmed) {
            "Maksimal $safeMax foto per unggahan. Hanya $safeMax foto pertama yang dipilih."
        } else {
            null
        }
        return GaleriPhotoLimitResult(
            photos = limited,
            wasTrimmed = wasTrimmed,
            originalCount = validUnique.size,
            noticeMessage = notice
        )
    }

    /**
     * Menyiapkan array/slot foto berjumlah tetap 10 slot (index 0..9 untuk Foto_1..Foto_10).
     * Sisa slot diisi string kosong ("") agar kolom tidak pernah bergeser dan tidak tercampur teks label.
     */
    fun normalizeFixedPhotoSlots(
        rawPhotos: List<String>,
        forSheet: Boolean = true,
        maxSlots: Int = MAX_PHOTOS_PER_UPLOAD
    ): List<String> {
        val slotCount = maxSlots.coerceIn(1, MAX_PHOTOS_PER_UPLOAD)
        val validPhotos = rawPhotos
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { item ->
                if (forSheet) GaleriSheetColumns.isValidSheetPhotoValue(item)
                else GaleriSheetColumns.isValidPhotoValue(item)
            }
            .map { item ->
                if (forSheet) PhotoStorageHelper.formatAsImageFormula(item) else item
            }
            .filter { it.isNotBlank() }
            .distinct()
            .take(slotCount)

        return List(slotCount) { idx ->
            validPhotos.getOrElse(idx) { "" }
        }
    }

    /**
     * Menggabungkan foto susulan ke slot berikutnya yang masih kosong (Foto_1..Foto_10)
     * tanpa menghapus atau menggeser foto yang sudah tersimpan di baris tersebut.
     */
    fun mergeFollowUpPhotoSlots(
        existingSlotsRaw: List<String>,
        followUpPhotosRaw: List<String>,
        forSheet: Boolean = false,
        maxSlots: Int = MAX_PHOTOS_PER_UPLOAD
    ): GaleriFollowUpMergeResult {
        val slotCount = maxSlots.coerceIn(1, MAX_PHOTOS_PER_UPLOAD)
        val slots = MutableList(slotCount) { "" }
        val seen = linkedSetOf<String>()

        fun normalizeValue(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val valid = if (forSheet) {
                GaleriSheetColumns.isValidSheetPhotoValue(trimmed)
            } else {
                GaleriSheetColumns.isValidPhotoValue(trimmed)
            }
            if (!valid) return ""
            return if (forSheet) PhotoStorageHelper.formatAsImageFormula(trimmed) else trimmed
        }

        fun identityKey(value: String): String {
            return PhotoStorageHelper.extractUrlFromFormula(value).trim()
        }

        // Pertahankan seluruh foto lama di posisi slot aslinya tanpa menggeser
        val expandedExisting = existingSlotsRaw
            .flatMap { item ->
                if (item.contains(",") && !item.trim().startsWith("=IMAGE(", ignoreCase = true)) {
                    item.split(",")
                } else {
                    listOf(item)
                }
            }
        var writeIdx = 0
        for (raw in expandedExisting) {
            if (writeIdx >= slotCount) break
            val normalized = normalizeValue(raw)
            if (normalized.isNotBlank()) {
                val key = identityKey(normalized)
                if (seen.add(key)) {
                    slots[writeIdx] = normalized
                    writeIdx++
                }
            }
        }

        // Siapkan foto susulan baru yang valid dan belum ada di baris
        val candidateFollowUps = followUpPhotosRaw
            .flatMap { item ->
                if (item.contains(",") && !item.trim().startsWith("=IMAGE(", ignoreCase = true)) {
                    item.split(",")
                } else {
                    listOf(item)
                }
            }
            .mapNotNull { raw ->
                val normalized = normalizeValue(raw)
                normalized.takeIf { it.isNotBlank() && seen.add(identityKey(it)) }
            }

        var addedCount = 0
        var droppedCount = 0
        for (followUp in candidateFollowUps) {
            val nextEmptyIdx = slots.indexOfFirst { it.isBlank() }
            if (nextEmptyIdx != -1) {
                slots[nextEmptyIdx] = followUp
                addedCount++
            } else {
                droppedCount++
            }
        }

        val wasTrimmed = droppedCount > 0
        val notice = if (wasTrimmed) {
            "Maksimal $slotCount foto per baris Galeri. $droppedCount foto melebihi batas tidak ditambahkan."
        } else {
            null
        }

        return GaleriFollowUpMergeResult(
            slots = slots,
            mergedPhotos = slots.filter { it.isNotBlank() },
            addedCount = addedCount,
            wasTrimmed = wasTrimmed,
            noticeMessage = notice
        )
    }

    /**
     * Mengganti satu slot foto (0..9) secara langsung di tempat tanpa menghapus atau menggeser foto lain.
     */
    fun replacePhotoSlotAt(
        existingSlotsRaw: List<String>,
        slotIndex: Int,
        newPhoto: String,
        forSheet: Boolean = false,
        maxSlots: Int = MAX_PHOTOS_PER_UPLOAD
    ): List<String> {
        val slotCount = maxSlots.coerceIn(1, MAX_PHOTOS_PER_UPLOAD)
        val slots = normalizeFixedPhotoSlots(existingSlotsRaw, forSheet = forSheet, maxSlots = slotCount).toMutableList()
        if (slotIndex !in 0 until slotCount) return slots
        val trimmedNew = newPhoto.trim()
        val isValid = if (forSheet) {
            GaleriSheetColumns.isValidSheetPhotoValue(trimmedNew)
        } else {
            GaleriSheetColumns.isValidPhotoValue(trimmedNew)
        }
        if (!isValid) return slots
        val formatted = if (forSheet) PhotoStorageHelper.formatAsImageFormula(trimmedNew) else trimmedNew
        val newKey = PhotoStorageHelper.extractUrlFromFormula(formatted).trim()
        // Hindari duplikasi jika foto yang sama sudah ada di slot lain
        val duplicateIdx = slots.indexOfFirst {
            it.isNotBlank() && PhotoStorageHelper.extractUrlFromFormula(it).trim() == newKey
        }
        if (duplicateIdx != -1 && duplicateIdx != slotIndex) {
            return slots
        }
        slots[slotIndex] = formatted
        return slots
    }

    /**
     * Menghasilkan daftar ID baris (induk + anak _2.._N) untuk penghapusan bersih di Spreadsheet.
     */
    fun candidateRowIdsForDeletion(baseId: String, photoCount: Int = MAX_PHOTOS_PER_UPLOAD): List<String> {
        val cleanBase = baseGaleriId(baseId)
        if (cleanBase.isBlank()) return emptyList()
        val maxPart = photoCount.coerceIn(1, MAX_PHOTOS_PER_UPLOAD)
        val result = mutableListOf(cleanBase)
        for (i in 2..maxPart) {
            result.add("${cleanBase}_$i")
        }
        return result
    }

    /**
     * Membuat 1 payload baris lengkap berbasis slot tetap 1..10 & nama header kolom eksplisit
     * (ID, Tanggal, Judul, Kategori, Keterangan, Foto_1..Foto_10, Petugas).
     */
    fun buildCombinedRowPayload(
        item: GaleriItem,
        sheetFormulas: List<String>,
        originalTanggal: String = "",
        preserveTanggal: Boolean = false,
        appendPhotos: Boolean = false
    ): JSONObject {
        val cleanId = item.id.trim().ifBlank { baseGaleriId(item.id) }
        val cleanJudul = stripPhotoSuffix(item.judul).trim()
        val cleanKategori = item.kategori.trim()
        val cleanKeterangan = item.keterangan.trim()
        val cleanPetugas = item.petugas.trim()
        val fixedSlots = normalizeFixedPhotoSlots(sheetFormulas, forSheet = true, maxSlots = MAX_PHOTOS_PER_UPLOAD)

        return JSONObject().apply {
            put("id", cleanId)
            put("ID", cleanId)
            put("tanggal", item.tanggal.trim())
            put("Tanggal", item.tanggal.trim())
            if (originalTanggal.isNotBlank()) {
                put("originalTanggal", originalTanggal.trim())
            }
            if (preserveTanggal) {
                put("preserveTanggal", true)
            }
            if (appendPhotos) {
                put("appendPhotos", true)
            }
            put("judul", cleanJudul)
            put("Judul", cleanJudul)
            put("kategori", cleanKategori)
            put("Kategori", cleanKategori)
            put("keterangan", cleanKeterangan)
            put("Keterangan", cleanKeterangan)
            put("foto", fixedSlots[0])
            for (slotIdx in 0 until MAX_PHOTOS_PER_UPLOAD) {
                val colNum = slotIdx + 1
                put("foto$colNum", fixedSlots[slotIdx])
                put("Foto_$colNum", fixedSlots[slotIdx])
            }
            put("petugas", cleanPetugas)
            put("Petugas", cleanPetugas)
        }
    }

    /**
     * Memecah 6..10 foto menjadi maksimal 2 baris (5 foto per baris) apabila Apps Script masih v2 (kolom Foto..Foto_5).
     */
    fun chunkPhotosForFiveColumnSheet(
        item: GaleriItem,
        sheetFormulas: List<String>
    ): List<Pair<String, JSONObject>> {
        val baseId = baseGaleriId(item.id)
        val cleanFormulas = normalizeFixedPhotoSlots(sheetFormulas, forSheet = true, maxSlots = MAX_PHOTOS_PER_UPLOAD)
            .filter { it.isNotBlank() }
        if (cleanFormulas.size <= 5) {
            return listOf(baseId to buildCombinedRowPayload(item.copy(id = baseId), cleanFormulas))
        }
        val firstBatch = cleanFormulas.take(5)
        val secondBatch = cleanFormulas.drop(5)
        val secondRowId = "${baseId}_6"
        return listOf(
            baseId to buildCombinedRowPayload(item.copy(id = baseId), firstBatch),
            secondRowId to buildCombinedRowPayload(item.copy(id = secondRowId), secondBatch)
        )
    }

    /**
     * Memecah 1 kegiatan multi-foto menjadi baris berurutan di kolom "Foto"
     * agar seluruh foto (2..10) tetap tersimpan rapi di Google Spreadsheet meskipun
     * Apps Script masih versi lama (yang hanya membaca kolom "Foto").
     */
    fun expandRowsForSingleColumnSheet(
        item: GaleriItem,
        sheetFormulas: List<String>
    ): List<GaleriSheetRowPayload> {
        val baseId = baseGaleriId(item.id)
        val cleanJudul = stripPhotoSuffix(item.judul)
        val cleanFormulas = normalizeFixedPhotoSlots(sheetFormulas, forSheet = true, maxSlots = MAX_PHOTOS_PER_UPLOAD)
            .filter { it.isNotBlank() }

        if (cleanFormulas.size <= 1) {
            val singleFormula = cleanFormulas.firstOrNull() ?: ""
            val json = JSONObject().apply {
                put("id", baseId)
                put("ID", baseId)
                put("tanggal", item.tanggal)
                put("Tanggal", item.tanggal)
                put("judul", cleanJudul)
                put("Judul", cleanJudul)
                put("kategori", item.kategori)
                put("Kategori", item.kategori)
                put("keterangan", item.keterangan)
                put("Keterangan", item.keterangan)
                put("foto", singleFormula)
                put("Foto_1", singleFormula)
                put("petugas", item.petugas)
                put("Petugas", item.petugas)
            }
            return listOf(GaleriSheetRowPayload(baseId, baseId, 1, singleFormula, json))
        }

        val total = cleanFormulas.size
        return cleanFormulas.mapIndexed { index, formula ->
            val part = index + 1
            val rowId = if (part == 1) baseId else "${baseId}_$part"
            val labeledJudul = if (cleanJudul.isNotBlank()) {
                "$cleanJudul (Foto $part/$total)"
            } else {
                "Dokumentasi (Foto $part/$total)"
            }
            val json = JSONObject().apply {
                put("id", rowId)
                put("ID", rowId)
                put("tanggal", item.tanggal)
                put("Tanggal", item.tanggal)
                put("judul", labeledJudul)
                put("Judul", labeledJudul)
                put("kategori", item.kategori)
                put("Kategori", item.kategori)
                put("keterangan", item.keterangan)
                put("Keterangan", item.keterangan)
                put("foto", formula)
                put("Foto_1", formula)
                put("petugas", item.petugas)
                put("Petugas", item.petugas)
            }
            GaleriSheetRowPayload(rowId, baseId, part, formula, json)
        }
    }

    /**
     * Menggabungkan kembali baris-baris foto bernomor (GAL-xxx, GAL-xxx_2.._10)
     * dari Spreadsheet menjadi 1 kartu GaleriItem yang rapi di dalam aplikasi.
     */
    fun mergeGroupedGaleriRows(rows: List<GaleriItem>): List<GaleriItem> {
        if (rows.isEmpty()) return emptyList()

        val orderedBaseIds = mutableListOf<String>()
        val grouped = LinkedHashMap<String, MutableList<GaleriItem>>()

        for (row in rows) {
            val baseId = baseGaleriId(row.id)
            if (!grouped.containsKey(baseId)) {
                orderedBaseIds.add(baseId)
                grouped[baseId] = mutableListOf()
            }
            grouped[baseId]!!.add(row)
        }

        return orderedBaseIds.mapNotNull { baseId ->
            val groupRows = grouped[baseId].orEmpty().sortedBy { partIndex(it.id) }
            val anchor = groupRows.firstOrNull { partIndex(it.id) == 1 }
                ?: groupRows.firstOrNull()
                ?: return@mapNotNull null

            val mergedPhotos = mutableListOf<String>()
            for (r in groupRows) {
                r.foto.split(",")
                    .map { it.trim() }
                    .filter { GaleriSheetColumns.isValidPhotoValue(it) }
                    .forEach { photo ->
                        if (photo !in mergedPhotos && mergedPhotos.size < MAX_PHOTOS_PER_UPLOAD) {
                            mergedPhotos.add(photo)
                        }
                    }
            }

            val cleanJudul = stripPhotoSuffix(anchor.judul).ifBlank {
                groupRows.firstNotNullOfOrNull { r ->
                    stripPhotoSuffix(r.judul).takeIf { it.isNotBlank() }
                } ?: ""
            }

            anchor.copy(
                id = baseId,
                judul = cleanJudul,
                tanggal = anchor.tanggal.ifBlank { groupRows.firstOrNull { it.tanggal.isNotBlank() }?.tanggal ?: "" },
                kategori = anchor.kategori.ifBlank { groupRows.firstOrNull { it.kategori.isNotBlank() }?.kategori ?: "Dokumentasi" },
                keterangan = anchor.keterangan.ifBlank { groupRows.firstOrNull { it.keterangan.isNotBlank() }?.keterangan ?: "" },
                petugas = anchor.petugas.ifBlank { groupRows.firstOrNull { it.petugas.isNotBlank() }?.petugas ?: "" },
                foto = mergedPhotos.joinToString(",")
            )
        }
    }
}
