package com.nhakhoaquangninh.telesales.data.local.room

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface FailedCallDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(event: FailedCallEntity)

    @Query("DELETE FROM failed_calls WHERE id = :id")
    fun delete(id: String)

    @Query("DELETE FROM failed_calls WHERE id = :id AND ownerUserId = :ownerUserId")
    fun deleteForOwner(id: String, ownerUserId: Int)

    @Query("SELECT * FROM failed_calls WHERE ownerUserId = :ownerUserId ORDER BY callAtMillis DESC")
    fun getByOwner(ownerUserId: Int): List<FailedCallEntity>

    @Query("SELECT * FROM failed_calls WHERE callId = :callId")
    fun getByCallId(callId: String): FailedCallEntity?

    @Query("DELETE FROM failed_calls WHERE callAtMillis < :startOfTodayMillis")
    fun deleteBefore(startOfTodayMillis: Long)
}
