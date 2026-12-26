package com.example.arcana.data.local

/** Runs [run]'s block in one database transaction: a user row and its queued change change together. */
interface LocalTransaction {
    suspend fun <T> run(block: suspend () -> T): T
}
