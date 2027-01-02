package com.getajob.tracker.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        JobPostEntity::class,
        JobCredentialEntity::class,
        DriveDocumentEntity::class,
        ScanLogEntity::class,
        InboxDocumentEntity::class,
        DailyDigestEntity::class,
        PendingDeletionEntity::class
    ],
    version = 7,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun jobPostDao(): JobPostDao
    abstract fun jobCredentialDao(): JobCredentialDao
    abstract fun driveDocumentDao(): DriveDocumentDao
    abstract fun inboxDocumentDao(): InboxDocumentDao
    abstract fun scanLogDao(): ScanLogDao
    abstract fun dailyDigestDao(): DailyDigestDao
    abstract fun pendingDeletionDao(): PendingDeletionDao

    companion object {
        internal const val DB_NAME = "get_a_job_encrypted.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE job_posts ADD COLUMN admitCardUrl TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN noticeUrl TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN resultUrl TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE job_posts ADD COLUMN seenAt INTEGER")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN rollNumber TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN examVenue TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN notes TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drive_documents ADD COLUMN sourceUri TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `inbox_documents` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`fileName` TEXT NOT NULL, " +
                        "`mimeType` TEXT NOT NULL, " +
                        "`sizeBytes` INTEGER NOT NULL, " +
                        "`stage` TEXT NOT NULL, " +
                        "`driveFileId` TEXT, " +
                        "`webViewLink` TEXT, " +
                        "`uploadState` TEXT NOT NULL, " +
                        "`localTempPath` TEXT, " +
                        "`sourceUri` TEXT, " +
                        "`detectedOrg` TEXT, " +
                        "`detectedPost` TEXT, " +
                        "`extractedSummary` TEXT, " +
                        "`uploadedAt` INTEGER, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE job_posts ADD COLUMN educationReqJson TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN reportingTimeText TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN examInstructions TEXT")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN openingAt INTEGER")
                db.execSQL("ALTER TABLE job_posts ADD COLUMN discoveredDateDhaka TEXT")
                db.execSQL("ALTER TABLE inbox_documents ADD COLUMN processingState TEXT NOT NULL DEFAULT 'NEEDS_REVIEW'")
                db.execSQL("ALTER TABLE inbox_documents ADD COLUMN extractedJson TEXT")
                db.execSQL("ALTER TABLE inbox_documents ADD COLUMN confidence REAL NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_logs ADD COLUMN newPostsCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE scan_logs ADD COLUMN digestDateDhaka TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `daily_digest` (" +
                        "`dateKey` TEXT NOT NULL, " +
                        "`newPostIdsJson` TEXT NOT NULL, " +
                        "`lastNotifiedHash` TEXT, " +
                        "`lastScanStatus` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`dateKey`))"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_deletions` (" +
                        "`postPrimaryId` TEXT NOT NULL, " +
                        "`orgName` TEXT NOT NULL, " +
                        "`postTitle` TEXT NOT NULL, " +
                        "`driveFolderId` TEXT, " +
                        "`driveRootFolderId` TEXT, " +
                        "`remainingDriveFileIdsJson` TEXT NOT NULL DEFAULT '[]', " +
                        "`status` TEXT NOT NULL, " +
                        "`lastError` TEXT, " +
                        "`retryCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`requestedAt` INTEGER NOT NULL, " +
                        "`completedAt` INTEGER, " +
                        "PRIMARY KEY(`postPrimaryId`))"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Transaction-safe drop of obsolete `feeDeadlineAt` compatible with all SQLite versions (API 26–37).
                // Snapshot child FK tables (job_credentials, drive_documents) so DROP TABLE job_posts cannot lose rows.
                val hasCreds = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='job_credentials'").use { it.moveToFirst() }
                val hasDocs = db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name='drive_documents'").use { it.moveToFirst() }
                if (hasCreds) db.execSQL("CREATE TEMP TABLE `_tmp_mig_jc` AS SELECT * FROM `job_credentials`")
                if (hasDocs) db.execSQL("CREATE TEMP TABLE `_tmp_mig_dd` AS SELECT * FROM `drive_documents`")

                val cols = "`postPrimaryId`, `circularId`, `orgName`, `shortName`, `postTitle`, `postTitleBn`, " +
                    "`rawVacancyText`, `parsedVacancy`, `applicationUrl`, `circularPdfUrl`, `admitCardUrl`, " +
                    "`noticeUrl`, `resultUrl`, `publishedAt`, `deadlineAt`, `firstSeenAt`, `status`, " +
                    "`formSubmittedAt`, `examDateAt`, `driveFolderId`, `isDismissed`, `seenAt`, `rollNumber`, " +
                    "`examVenue`, `notes`, `educationReqJson`, `reportingTimeText`, `examInstructions`, " +
                    "`openingAt`, `discoveredDateDhaka`"
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_posts_new` (" +
                        "`postPrimaryId` TEXT NOT NULL, `circularId` TEXT, `orgName` TEXT NOT NULL, `shortName` TEXT, " +
                        "`postTitle` TEXT NOT NULL, `postTitleBn` TEXT, `rawVacancyText` TEXT NOT NULL, `parsedVacancy` INTEGER, " +
                        "`applicationUrl` TEXT, `circularPdfUrl` TEXT, `admitCardUrl` TEXT, `noticeUrl` TEXT, `resultUrl` TEXT, " +
                        "`publishedAt` INTEGER, `deadlineAt` INTEGER, `firstSeenAt` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                        "`formSubmittedAt` INTEGER, `examDateAt` INTEGER, `driveFolderId` TEXT, `isDismissed` INTEGER NOT NULL, " +
                        "`seenAt` INTEGER, `rollNumber` TEXT, `examVenue` TEXT, `notes` TEXT, `educationReqJson` TEXT, " +
                        "`reportingTimeText` TEXT, `examInstructions` TEXT, `openingAt` INTEGER, `discoveredDateDhaka` TEXT, " +
                        "PRIMARY KEY(`postPrimaryId`))"
                )
                db.execSQL("INSERT INTO `job_posts_new` ($cols) SELECT $cols FROM `job_posts`")
                db.execSQL("DROP TABLE `job_posts`")
                db.execSQL("ALTER TABLE `job_posts_new` RENAME TO `job_posts`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_posts_status` ON `job_posts` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_posts_deadlineAt` ON `job_posts` (`deadlineAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_job_posts_parsedVacancy` ON `job_posts` (`parsedVacancy`)")

                if (hasCreds) {
                    db.execSQL("INSERT OR REPLACE INTO `job_credentials` SELECT * FROM `_tmp_mig_jc`")
                    db.execSQL("DROP TABLE `_tmp_mig_jc`")
                }
                if (hasDocs) {
                    db.execSQL("INSERT OR REPLACE INTO `drive_documents` SELECT * FROM `_tmp_mig_dd`")
                    db.execSQL("DROP TABLE `_tmp_mig_dd`")
                }
            }
        }

        @Volatile
        private var instance: AppDatabase? = null
        private val initMutex = Mutex()

        suspend fun getInstance(context: Context, cryptoManager: CryptoManager): AppDatabase {
            instance?.let { return it }
            return initMutex.withLock {
                instance?.let { return@withLock it }
                System.loadLibrary("sqlcipher")
                val passphrase = cryptoManager.getOrCreateDbPassphrase()
                val factory = SupportOpenHelperFactory(passphrase)
                val db = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DB_NAME
                )
                    .openHelperFactory(factory)
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                    .build()
                passphrase.fill(0)
                instance = db
                db
            }
        }
    }
}
