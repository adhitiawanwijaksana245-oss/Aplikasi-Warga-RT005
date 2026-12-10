package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.example.data.model.GaleriItem
import com.example.data.model.GaleriSheetColumns
import com.example.util.GaleriMultiPhotoHelper

@Entity(tableName = "galeri")
data class GaleriEntity(
    @PrimaryKey val id: String,
    val tanggal: String,
    val judul: String,
    val kategori: String = "Dokumentasi",
    val keterangan: String = "",
    val foto1: String = "",
    val foto2: String = "",
    val foto3: String = "",
    val foto4: String = "",
    val foto5: String = "",
    val foto6: String = "",
    val foto7: String = "",
    val foto8: String = "",
    val foto9: String = "",
    val foto10: String = "",
    val petugas: String = "",
    val lastModified: Long = System.currentTimeMillis(),
    val syncStatus: String = SYNC_STATUS_SYNCED
) {
    fun toGaleriItem(): GaleriItem {
        val orderedPhotos = listOf(
            foto1, foto2, foto3, foto4, foto5,
            foto6, foto7, foto8, foto9, foto10
        ).map { it.trim() }
            .filter { GaleriSheetColumns.isValidPhotoValue(it) }
            .distinct()
            .take(GaleriSheetColumns.MAX_PHOTO_SLOTS)

        return GaleriItem(
            id = id,
            tanggal = tanggal,
            judul = judul,
            kategori = kategori.ifBlank { "Dokumentasi" },
            keterangan = keterangan,
            foto = orderedPhotos.joinToString(","),
            petugas = petugas
        )
    }

    companion object {
        const val SYNC_STATUS_SYNCED = "SYNCED"
        const val SYNC_STATUS_PENDING_UPLOAD = "PENDING_UPLOAD"
        const val SYNC_STATUS_PENDING_DELETE = "PENDING_DELETE"

        fun fromGaleriItem(item: GaleriItem, status: String = SYNC_STATUS_SYNCED): GaleriEntity {
            val fixedSlots = GaleriMultiPhotoHelper.normalizeFixedPhotoSlots(
                rawPhotos = item.foto.split(","),
                forSheet = false,
                maxSlots = GaleriSheetColumns.MAX_PHOTO_SLOTS
            )
            return GaleriEntity(
                id = item.id,
                tanggal = item.tanggal,
                judul = GaleriMultiPhotoHelper.stripPhotoSuffix(item.judul),
                kategori = item.kategori.ifBlank { "Dokumentasi" },
                keterangan = item.keterangan,
                foto1 = fixedSlots.getOrElse(0) { "" },
                foto2 = fixedSlots.getOrElse(1) { "" },
                foto3 = fixedSlots.getOrElse(2) { "" },
                foto4 = fixedSlots.getOrElse(3) { "" },
                foto5 = fixedSlots.getOrElse(4) { "" },
                foto6 = fixedSlots.getOrElse(5) { "" },
                foto7 = fixedSlots.getOrElse(6) { "" },
                foto8 = fixedSlots.getOrElse(7) { "" },
                foto9 = fixedSlots.getOrElse(8) { "" },
                foto10 = fixedSlots.getOrElse(9) { "" },
                petugas = item.petugas.trim(),
                syncStatus = status
            )
        }
    }
}
