package com.example.nailnutri.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [NailAnalysisResultEntity::class, SessionReportEntity::class],
    version = 2,
    exportSchema = false
)
abstract class NailDatabase : RoomDatabase() {

    abstract fun nailResultDao(): NailResultDao

    companion object {
        @Volatile
        private var INSTANCE: NailDatabase? = null

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE nail_analysis_results ADD COLUMN confidence REAL")
            }
        }

        fun getDatabase(context: Context): NailDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    NailDatabase::class.java,
                    "nail_nutri_database"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
