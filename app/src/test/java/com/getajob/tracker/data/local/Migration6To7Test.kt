package com.getajob.tracker.data.local

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies Room MIGRATION_6_7 safely drops the obsolete `feeDeadlineAt` column
 * while preserving every existing `job_posts` row and child credential record.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class Migration6To7Test {

    @Test
    fun migration6To7_dropsFeeDeadlineAt_andPreservesAllExistingRowsAndChildRecords() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_mig_6_7.db"
        ctx.deleteDatabase(dbName)

        val callback = object : SupportSQLiteOpenHelper.Callback(6) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL("PRAGMA foreign_keys = ON")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_posts` (" +
                        "`postPrimaryId` TEXT NOT NULL, `circularId` TEXT, `orgName` TEXT NOT NULL, `shortName` TEXT, " +
                        "`postTitle` TEXT NOT NULL, `postTitleBn` TEXT, `rawVacancyText` TEXT NOT NULL, `parsedVacancy` INTEGER, " +
                        "`applicationUrl` TEXT, `circularPdfUrl` TEXT, `admitCardUrl` TEXT, `noticeUrl` TEXT, `resultUrl` TEXT, " +
                        "`publishedAt` INTEGER, `deadlineAt` INTEGER, `firstSeenAt` INTEGER NOT NULL, `status` TEXT NOT NULL, " +
                        "`formSubmittedAt` INTEGER, `feeDeadlineAt` INTEGER, `examDateAt` INTEGER, `driveFolderId` TEXT, " +
                        "`isDismissed` INTEGER NOT NULL, `seenAt` INTEGER, `rollNumber` TEXT, `examVenue` TEXT, `notes` TEXT, " +
                        "`educationReqJson` TEXT, `reportingTimeText` TEXT, `examInstructions` TEXT, `openingAt` INTEGER, " +
                        "`discoveredDateDhaka` TEXT, PRIMARY KEY(`postPrimaryId`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `job_credentials` (" +
                        "`postPrimaryId` TEXT NOT NULL, `teletalkSubdomain` TEXT, `userId` TEXT NOT NULL, " +
                        "`password` TEXT NOT NULL, `paymentRef` TEXT, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`postPrimaryId`), " +
                        "FOREIGN KEY(`postPrimaryId`) REFERENCES `job_posts`(`postPrimaryId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "INSERT INTO `job_posts` (`postPrimaryId`, `orgName`, `postTitle`, `rawVacancyText`, `firstSeenAt`, `status`, `formSubmittedAt`, `feeDeadlineAt`, `isDismissed`) " +
                        "VALUES ('p101', 'Alpha Org', 'Engineer', '5', 1000, 'APPLIED', 2000, 999999, 0)"
                )
                db.execSQL(
                    "INSERT INTO `job_credentials` (`postPrimaryId`, `userId`, `password`, `updatedAt`) " +
                        "VALUES ('p101', 'USR_MIG', 'PASS_MIG', 3000)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `drive_documents` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `postPrimaryId` TEXT NOT NULL, " +
                        "`stage` TEXT NOT NULL, `sequenceNumber` INTEGER NOT NULL, `fileName` TEXT NOT NULL, " +
                        "`mimeType` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `driveFileId` TEXT, " +
                        "`webViewLink` TEXT, `uploadState` TEXT NOT NULL, `localTempPath` TEXT, " +
                        "`uploadedAt` INTEGER, `sourceUri` TEXT, " +
                        "FOREIGN KEY(`postPrimaryId`) REFERENCES `job_posts`(`postPrimaryId`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "INSERT INTO `drive_documents` (`id`, `postPrimaryId`, `stage`, `sequenceNumber`, `fileName`, `mimeType`, `sizeBytes`, `driveFileId`, `uploadState`) " +
                        "VALUES (42, 'p101', 'APPLICANT_COPY', 2, '02_Applicant_Copy.pdf', 'application/pdf', 12345, 'drv_42', 'UPLOADED')"
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val config = SupportSQLiteOpenHelper.Configuration.builder(ctx)
            .name(dbName)
            .callback(callback)
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        val db = helper.writableDatabase

        AppDatabase.MIGRATION_6_7.migrate(db)

        val cols = mutableSetOf<String>()
        db.query("PRAGMA table_info(`job_posts`)").use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        assertFalse("feeDeadlineAt column must be removed", "feeDeadlineAt" in cols)
        assertTrue("formSubmittedAt must remain", "formSubmittedAt" in cols)

        db.query("SELECT postPrimaryId, orgName, status, formSubmittedAt FROM job_posts").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("p101", c.getString(0))
            assertEquals("Alpha Org", c.getString(1))
            assertEquals("APPLIED", c.getString(2))
            assertEquals(2000L, c.getLong(3))
        }
        db.query("SELECT userId FROM job_credentials WHERE postPrimaryId = 'p101'").use { c ->
            assertTrue("Child credential must survive migration (no FK cascade delete)", c.moveToFirst())
            assertEquals("USR_MIG", c.getString(0))
        }
        db.query("SELECT id, fileName, driveFileId FROM drive_documents WHERE postPrimaryId = 'p101'").use { c ->
            assertTrue("Child document must survive migration with exact ID", c.moveToFirst())
            assertEquals(42L, c.getLong(0))
            assertEquals("02_Applicant_Copy.pdf", c.getString(1))
            assertEquals("drv_42", c.getString(2))
        }
        helper.close()
        ctx.deleteDatabase(dbName)
    }
}
