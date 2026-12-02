package com.nhakhoaquangninh.telesales.data.local.room

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [CallRecordEntity::class, FailedCallEntity::class],
    version = 7,
    exportSchema = false
)
abstract class TelesalesDatabase : RoomDatabase() {
    abstract fun callRecordDao(): CallRecordDao
    abstract fun failedCallDao(): FailedCallDao

    companion object {
        @Volatile
        private var INSTANCE: TelesalesDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN isAnswered INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN callId TEXT")
                db.execSQL("ALTER TABLE call_records ADD COLUMN ownerUserId INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE call_records ADD COLUMN careType INTEGER")
                db.execSQL("ALTER TABLE call_records ADD COLUMN startedAtMillis INTEGER NOT NULL DEFAULT 0")

                db.execSQL("ALTER TABLE failed_calls ADD COLUMN callId TEXT")
                db.execSQL("ALTER TABLE failed_calls ADD COLUMN ownerUserId INTEGER NOT NULL DEFAULT -1")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN latitude REAL")
                db.execSQL("ALTER TABLE call_records ADD COLUMN longitude REAL")
                db.execSQL("ALTER TABLE failed_calls ADD COLUMN latitude REAL")
                db.execSQL("ALTER TABLE failed_calls ADD COLUMN longitude REAL")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN uploadGeneration INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX index_call_records_startedAtMillis ON call_records(startedAtMillis)")
                db.execSQL("CREATE INDEX index_call_records_status_startedAtMillis ON call_records(status, startedAtMillis)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN recordingDecisionSource TEXT")
                db.execSQL("ALTER TABLE call_records ADD COLUMN lastRecoveryDecision TEXT")
                // Older reviewed uploads did not persist how the recording was selected.
                db.execSQL("""UPDATE call_records SET recordingDecisionSource = 'legacy_review'
                    WHERE uploadGeneration > 0 AND status IN ('PENDING', 'UPLOADING', 'RETRYABLE')""")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE call_records ADD COLUMN usesFullWorkName INTEGER NOT NULL DEFAULT 0")
                db.execSQL("""UPDATE call_records SET recordingUri = NULL
                    WHERE status = 'NEEDS_REVIEW' AND failureReason IN ('AMBIGUOUS_MATCH', 'recording_too_large')""")
            }
        }

        fun getDatabase(context: Context): TelesalesDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TelesalesDatabase::class.java,
                    "telesales_database"
                )
                    // allowMainThreadQueries is used safely because the legacy API was synchronous via SharedPreferences.
                    // We preserve this to avoid massive refactoring of callers.
                    .allowMainThreadQueries()
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
