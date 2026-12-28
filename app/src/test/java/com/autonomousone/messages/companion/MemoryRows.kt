package com.autonomousone.messages.companion

/** In-memory [LinkRows]; [failSave] models a write that never reaches disk. */
class MemoryRows : LinkRows {
    var rows: Map<String, String>? = null
    var failSave = false

    override fun present() = rows != null
    override fun load(): Map<String, String>? = rows
    override fun save(rows: Map<String, String>) {
        check(!failSave) { "disk full" }
        this.rows = rows.toMap()
    }

    override fun clear() {
        rows = null
    }
}
