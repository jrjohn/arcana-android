package com.example.arcana.data.local.migration

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Lets a queued change hold every editable field (Room schema 5 -> 6) and keeps the changes that are
 * already queued.
 *
 * Old rows only hold a name. The missing fields are taken from the local user while that row still
 * carries the queued name. If a sync of the old version has already overwritten the user, its values
 * are the server's, so the fields stay NULL and only the name is sent, as before.
 */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        listOf("email", "firstName", "lastName", "avatar").forEach { column ->
            db.execSQL("ALTER TABLE `UserChange` ADD COLUMN `$column` TEXT")
        }
        db.execSQL("ALTER TABLE `UserChange` ADD COLUMN `refusedCode` INTEGER")
        db.execSQL(
            """
            UPDATE `UserChange` SET
                `email` = (SELECT u.`email` FROM `User` u WHERE u.`id` = `UserChange`.`userId`),
                `firstName` = (SELECT u.`firstName` FROM `User` u WHERE u.`id` = `UserChange`.`userId`),
                `lastName` = (SELECT u.`lastName` FROM `User` u WHERE u.`id` = `UserChange`.`userId`),
                `avatar` = (SELECT u.`avatar` FROM `User` u WHERE u.`id` = `UserChange`.`userId`)
            WHERE `type` <> 'DELETE' AND EXISTS (
                SELECT 1 FROM `User` u
                WHERE u.`id` = `UserChange`.`userId`
                  AND COALESCE(NULLIF(TRIM(u.`firstName` || ' ' || u.`lastName`), ''), u.`email`) = `UserChange`.`name`
            )
            """.trimIndent()
        )
    }
}
