package com.mehtasankets.mmflow.dao

fun main() {
    val dbPath = System.getenv("MMFLOW_DB_PATH") ?: error("MMFLOW_DB_PATH must be set for DB bootstrap")
    migrate(dbPath)
    println("Database schema is up to date at $dbPath")
}
