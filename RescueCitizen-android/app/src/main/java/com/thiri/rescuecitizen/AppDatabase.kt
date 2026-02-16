package com.thiri.rescuecitizen

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AffectedPlaceEntity::class,
        AlertEntity::class,
        SosSentEntity::class // ✅ NEW
    ],
    version = 4, // ✅ BUMP
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun affectedPlaceDao(): AffectedPlaceDao
    abstract fun alertDao(): AlertDao
    abstract fun sosSentDao(): SosSentDao // ✅ NEW

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        fun get(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val inst = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "rescuecitizen.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4) // ✅ ADD
                    .build()
                INSTANCE = inst
                inst
            }
        }

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE affected_places ADD COLUMN caseId TEXT")
                db.execSQL("ALTER TABLE affected_places ADD COLUMN status TEXT")
                db.execSQL("ALTER TABLE affected_places ADD COLUMN note TEXT")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS alerts (
                        id TEXT NOT NULL PRIMARY KEY,
                        region TEXT,
                        message TEXT NOT NULL,
                        severity TEXT NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_alerts_createdAt ON alerts(createdAt)")
            }
        }

        // ✅ NEW: create sos_sent table
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS sos_sent (
                        id TEXT NOT NULL PRIMARY KEY,
                        caseId TEXT NOT NULL,
                        region TEXT NOT NULL,
                        type TEXT NOT NULL,
                        note TEXT,
                        lat REAL NOT NULL,
                        lng REAL NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sos_sent_caseId_createdAt ON sos_sent(caseId, createdAt)")
            }
        }
    }
}
