package com.allfiction.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(entities = [ClipEntity::class], version = 1, exportSchema = false)
@TypeConverters(ClipConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun clipDao(): ClipDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "allfiction.db",
                ).build().also { instance = it }
            }
    }
}

/**
 * 상태 전환 규칙([ClipState.canMoveTo])을 지키면서 DB 를 바꾸는 얇은 래퍼.
 * 잘못된 전환은 예외 대신 false 를 돌려줍니다.
 */
class ClipStore(val dao: ClipDao) {

    suspend fun move(id: Long, from: ClipState, to: ClipState): Boolean {
        if (!from.canMoveTo(to)) return false
        return dao.compareAndSetState(id, from, to, System.currentTimeMillis()) == 1
    }

    /** 현재 상태를 읽고 규칙에 맞으면 다른 필드와 함께 바꿉니다. */
    suspend fun moveWith(id: Long, to: ClipState, block: (ClipEntity) -> ClipEntity = { it }): ClipEntity? {
        val current = dao.get(id) ?: return null
        if (!current.state.canMoveTo(to)) return null
        val next = block(current).copy(state = to, updatedAt = System.currentTimeMillis())
        dao.update(next)
        return next
    }
}
