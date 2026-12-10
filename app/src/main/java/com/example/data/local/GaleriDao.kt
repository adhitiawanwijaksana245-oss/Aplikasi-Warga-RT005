package com.example.data.local

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface GaleriDao {
    @Query("SELECT * FROM galeri WHERE syncStatus != 'PENDING_DELETE' ORDER BY tanggal DESC, id DESC")
    fun getAllGaleriFlow(): Flow<List<GaleriEntity>>

    @Query("SELECT * FROM galeri WHERE syncStatus != 'PENDING_DELETE' ORDER BY tanggal DESC, id DESC")
    suspend fun getAllGaleriList(): List<GaleriEntity>

    @Query("SELECT * FROM galeri WHERE syncStatus IN ('PENDING_UPLOAD', 'PENDING_DELETE')")
    suspend fun getPendingSyncGaleri(): List<GaleriEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGaleri(item: GaleriEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertGaleriList(items: List<GaleriEntity>)

    @Query("UPDATE galeri SET syncStatus = 'PENDING_DELETE' WHERE id = :id")
    suspend fun markGaleriPendingDelete(id: String)

    @Query("DELETE FROM galeri WHERE id = :id")
    suspend fun deleteGaleriById(id: String)

    @Query("DELETE FROM galeri")
    suspend fun clearAllGaleri()

    @Transaction
    suspend fun replaceAllGaleri(items: List<GaleriEntity>) {
        clearAllGaleri()
        if (items.isNotEmpty()) {
            insertGaleriList(items)
        }
    }
}
