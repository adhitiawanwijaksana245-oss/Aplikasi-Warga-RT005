package com.example

import com.example.data.model.GaleriItem
import com.example.util.GaleriMultiPhotoHelper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GaleriMultiPhotoHelperTest {

    @Test
    fun expandRowsForSingleColumnSheet_splitsMultiPhotoIntoOrderedSheetRows() {
        val item = GaleriItem(
            id = "GAL-1794515132963",
            tanggal = "2026-11-12",
            judul = "Kerja Bakti Minggu",
            kategori = "Dokumentasi",
            keterangan = "Pembersihan saluran air",
            foto = "https://iili.io/1.jpg,https://iili.io/2.jpg,https://iili.io/3.jpg",
            petugas = "Seksi Kebersihan"
        )
        val formulas = listOf(
            "=IMAGE(\"https://iili.io/1.jpg\")",
            "=IMAGE(\"https://iili.io/2.jpg\")",
            "=IMAGE(\"https://iili.io/3.jpg\")"
        )

        val rows = GaleriMultiPhotoHelper.expandRowsForSingleColumnSheet(item, formulas)

        assertEquals(3, rows.size)
        assertEquals("GAL-1794515132963", rows[0].rowId)
        assertEquals("GAL-1794515132963_2", rows[1].rowId)
        assertEquals("GAL-1794515132963_3", rows[2].rowId)

        assertEquals("Kerja Bakti Minggu (Foto 1/3)", rows[0].json.getString("judul"))
        assertEquals("Kerja Bakti Minggu (Foto 2/3)", rows[1].json.getString("judul"))
        assertEquals("Kerja Bakti Minggu (Foto 3/3)", rows[2].json.getString("judul"))

        assertEquals("=IMAGE(\"https://iili.io/1.jpg\")", rows[0].json.getString("foto"))
        assertEquals("=IMAGE(\"https://iili.io/2.jpg\")", rows[1].json.getString("foto"))
        assertEquals("=IMAGE(\"https://iili.io/3.jpg\")", rows[2].json.getString("foto"))
    }

    @Test
    fun mergeGroupedGaleriRows_combinesSplitRowsBackIntoSingleCardInOrder() {
        val rows = listOf(
            GaleriItem(
                id = "GAL-1794515132963_3",
                tanggal = "2026-11-12",
                judul = "Kerja Bakti Minggu (Foto 3/3)",
                kategori = "Dokumentasi",
                keterangan = "Pembersihan saluran air",
                foto = "https://iili.io/3.jpg",
                petugas = "Pak Budi"
            ),
            GaleriItem(
                id = "GAL-1794515132963",
                tanggal = "2026-11-12",
                judul = "Kerja Bakti Minggu (Foto 1/3)",
                kategori = "Dokumentasi",
                keterangan = "Pembersihan saluran air",
                foto = "https://iili.io/1.jpg",
                petugas = "Pak Budi"
            ),
            GaleriItem(
                id = "GAL-1794515132963_2",
                tanggal = "2026-11-12",
                judul = "Kerja Bakti Minggu (Foto 2/3)",
                kategori = "Dokumentasi",
                keterangan = "Pembersihan saluran air",
                foto = "https://iili.io/2.jpg",
                petugas = "Pak Budi"
            ),
            GaleriItem(
                id = "GAL-999",
                tanggal = "2026-11-10",
                judul = "Rapat RT",
                kategori = "Dokumentasi",
                keterangan = "Rapat bulanan",
                foto = "https://iili.io/single.jpg",
                petugas = "Sekretaris"
            )
        )

        val merged = GaleriMultiPhotoHelper.mergeGroupedGaleriRows(rows)

        assertEquals(2, merged.size)
        assertEquals("GAL-1794515132963", merged[0].id)
        assertEquals("Kerja Bakti Minggu", merged[0].judul)
        assertEquals(
            "https://iili.io/1.jpg,https://iili.io/2.jpg,https://iili.io/3.jpg",
            merged[0].foto
        )
        assertEquals("GAL-999", merged[1].id)
        assertEquals("Rapat RT", merged[1].judul)
        assertEquals("https://iili.io/single.jpg", merged[1].foto)
    }

    @Test
    fun buildCombinedRowPayload_includesAllFivePhotoColumnsForV2Script() {
        val item = GaleriItem(
            id = "GAL-555",
            tanggal = "2026-11-12",
            judul = "Lomba 17an (Foto 1/5)",
            kategori = "Dokumentasi",
            keterangan = "Warga berkumpul",
            petugas = "Karang Taruna"
        )
        val formulas = (1..5).map { "=IMAGE(\"https://iili.io/$it.jpg\")" }

        val json = GaleriMultiPhotoHelper.buildCombinedRowPayload(item, formulas)

        assertEquals("GAL-555", json.getString("id"))
        assertEquals("Lomba 17an", json.getString("judul"))
        assertEquals("=IMAGE(\"https://iili.io/1.jpg\")", json.getString("foto"))
        assertEquals("=IMAGE(\"https://iili.io/2.jpg\")", json.getString("foto2"))
        assertEquals("=IMAGE(\"https://iili.io/3.jpg\")", json.getString("foto3"))
        assertEquals("=IMAGE(\"https://iili.io/4.jpg\")", json.getString("foto4"))
        assertEquals("=IMAGE(\"https://iili.io/5.jpg\")", json.getString("foto5"))
        assertEquals("", json.getString("foto6"))
    }

    @Test
    fun buildCombinedRowPayload_includesAllTenPhotoColumns() {
        val item = GaleriItem(
            id = "GAL-777",
            tanggal = "2026-11-14",
            judul = "Karnaval RT 005",
            kategori = "Dokumentasi",
            keterangan = "Sepuluh foto kegiatan",
            petugas = "Seksi Dokumentasi"
        )
        val formulas = (1..10).map { "=IMAGE(\"https://iili.io/$it.jpg\")" }

        val json = GaleriMultiPhotoHelper.buildCombinedRowPayload(item, formulas)

        assertEquals("GAL-777", json.getString("id"))
        for (i in 1..10) {
            val key = if (i == 1) "foto" else "foto$i"
            assertEquals("=IMAGE(\"https://iili.io/$i.jpg\")", json.getString(key))
        }
    }

    @Test
    fun chunkPhotosForFiveColumnSheet_splitsTenPhotosIntoTwoRowsAndMergesBack() {
        val item = GaleriItem(
            id = "GAL-888",
            tanggal = "2026-11-14",
            judul = "Kerja Bakti Akbar",
            kategori = "Dokumentasi",
            keterangan = "10 foto lengkap",
            petugas = "Pengurus"
        )
        val formulas = (1..10).map { "=IMAGE(\"https://iili.io/$it.jpg\")" }

        val chunks = GaleriMultiPhotoHelper.chunkPhotosForFiveColumnSheet(item, formulas)

        assertEquals(2, chunks.size)
        assertEquals("GAL-888", chunks[0].first)
        assertEquals("GAL-888_6", chunks[1].first)
        assertEquals("=IMAGE(\"https://iili.io/1.jpg\")", chunks[0].second.getString("foto"))
        assertEquals("=IMAGE(\"https://iili.io/5.jpg\")", chunks[0].second.getString("foto5"))
        assertEquals("=IMAGE(\"https://iili.io/6.jpg\")", chunks[1].second.getString("foto"))
        assertEquals("=IMAGE(\"https://iili.io/10.jpg\")", chunks[1].second.getString("foto5"))

        val rowItems = chunks.map { (rowId, json) ->
            val fotos = listOf("foto", "foto2", "foto3", "foto4", "foto5")
                .map { com.example.util.PhotoStorageHelper.extractUrlFromFormula(json.optString(it, "")) }
                .filter { it.isNotBlank() }
            item.copy(id = rowId, foto = fotos.joinToString(","))
        }
        val merged = GaleriMultiPhotoHelper.mergeGroupedGaleriRows(rowItems)
        assertEquals(1, merged.size)
        assertEquals(
            (1..10).joinToString(",") { "https://iili.io/$it.jpg" },
            merged[0].foto
        )
    }

    @Test
    fun candidateRowIdsForDeletion_returnsBaseAndSuffixes() {
        assertEquals(
            listOf("GAL-100", "GAL-100_2", "GAL-100_3"),
            GaleriMultiPhotoHelper.candidateRowIdsForDeletion("GAL-100", photoCount = 3)
        )
        assertEquals(
            10,
            GaleriMultiPhotoHelper.candidateRowIdsForDeletion("GAL-100", photoCount = 10).size
        )
    }

    @Test
    fun enforceMaxPhotos_limitsToFirstTenAndProvidesClearNotice() {
        val twelveUrls = (1..12).map { "https://iili.io/$it.jpg" }
        val result = GaleriMultiPhotoHelper.enforceMaxPhotos(twelveUrls, maxPhotos = 10)

        org.junit.Assert.assertTrue(result.wasTrimmed)
        assertEquals(12, result.originalCount)
        assertEquals(10, result.photos.size)
        assertEquals("https://iili.io/1.jpg", result.photos.first())
        assertEquals("https://iili.io/10.jpg", result.photos.last())
        org.junit.Assert.assertTrue(result.noticeMessage?.contains("Maksimal 10 foto") == true)
    }

    @Test
    fun normalizeFixedPhotoSlots_alwaysProducesTenSlotsWithEmptyPaddingAndNoText() {
        val fivePhotosWithStrayLabel = listOf(
            "https://iili.io/a1.jpg",
            "https://iili.io/a2.jpg",
            "Kerja Bakti RT",
            "https://iili.io/a3.jpg",
            "https://iili.io/a4.jpg",
            "https://iili.io/a5.jpg",
            "Pak Budi"
        )
        val slots = GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(fivePhotosWithStrayLabel, forSheet = true)

        assertEquals(10, slots.size)
        assertEquals("=IMAGE(\"https://iili.io/a1.jpg\")", slots[0])
        assertEquals("=IMAGE(\"https://iili.io/a2.jpg\")", slots[1])
        assertEquals("=IMAGE(\"https://iili.io/a3.jpg\")", slots[2])
        assertEquals("=IMAGE(\"https://iili.io/a4.jpg\")", slots[3])
        assertEquals("=IMAGE(\"https://iili.io/a5.jpg\")", slots[4])
        for (i in 5..9) {
            assertEquals("", slots[i])
        }
    }

    @Test
    fun mergeFollowUpPhotoSlots_appendsToNextEmptySlotsWithoutShiftingExistingOrExceedingTen() {
        val existingThree = listOf(
            "https://iili.io/e1.jpg",
            "https://iili.io/e2.jpg",
            "https://iili.io/e3.jpg"
        )
        val followUpFour = listOf(
            "https://iili.io/e2.jpg", // duplikat -> harus diabaikan
            "https://iili.io/f4.jpg",
            "Panitia RT", // teks label -> harus diabaikan
            "https://iili.io/f5.jpg",
            "https://iili.io/f6.jpg",
            "https://iili.io/f7.jpg"
        )

        val merged = GaleriMultiPhotoHelper.mergeFollowUpPhotoSlots(
            existingSlotsRaw = existingThree,
            followUpPhotosRaw = followUpFour,
            forSheet = true
        )

        assertEquals(7, merged.mergedPhotos.size)
        assertEquals(4, merged.addedCount)
        org.junit.Assert.assertFalse(merged.wasTrimmed)
        assertEquals("=IMAGE(\"https://iili.io/e1.jpg\")", merged.slots[0])
        assertEquals("=IMAGE(\"https://iili.io/e2.jpg\")", merged.slots[1])
        assertEquals("=IMAGE(\"https://iili.io/e3.jpg\")", merged.slots[2])
        assertEquals("=IMAGE(\"https://iili.io/f4.jpg\")", merged.slots[3])
        assertEquals("=IMAGE(\"https://iili.io/f5.jpg\")", merged.slots[4])
        assertEquals("=IMAGE(\"https://iili.io/f6.jpg\")", merged.slots[5])
        assertEquals("=IMAGE(\"https://iili.io/f7.jpg\")", merged.slots[6])
        for (i in 7..9) {
            assertEquals("", merged.slots[i])
        }

        // Tambah susulan lagi melebihi 10 -> hanya mengisi sisa slot 8..10
        val extraFive = (8..12).map { "https://iili.io/f$it.jpg" }
        val capped = GaleriMultiPhotoHelper.mergeFollowUpPhotoSlots(
            existingSlotsRaw = merged.mergedPhotos,
            followUpPhotosRaw = extraFive,
            forSheet = true
        )
        assertEquals(10, capped.mergedPhotos.size)
        assertEquals(3, capped.addedCount)
        org.junit.Assert.assertTrue(capped.wasTrimmed)
        assertEquals("=IMAGE(\"https://iili.io/f10.jpg\")", capped.slots[9])
    }

    @Test
    fun replacePhotoSlotAt_replacesTargetSlotInPlaceWithoutShiftingNeighbors() {
        val original = listOf(
            "https://iili.io/s1.jpg",
            "https://iili.io/s2.jpg",
            "https://iili.io/s3.jpg"
        )
        val replaced = GaleriMultiPhotoHelper.replacePhotoSlotAt(
            existingSlotsRaw = original,
            slotIndex = 1,
            newPhoto = "https://iili.io/s2_new.jpg",
            forSheet = true
        )

        assertEquals(10, replaced.size)
        assertEquals("=IMAGE(\"https://iili.io/s1.jpg\")", replaced[0])
        assertEquals("=IMAGE(\"https://iili.io/s2_new.jpg\")", replaced[1])
        assertEquals("=IMAGE(\"https://iili.io/s3.jpg\")", replaced[2])
        for (i in 3..9) {
            assertEquals("", replaced[i])
        }
    }
}
