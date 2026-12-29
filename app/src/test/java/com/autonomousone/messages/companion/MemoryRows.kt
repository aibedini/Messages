package com.autonomousone.messages.companion

/** In-memory [LinkRows]; [failSave] models a write that never reaches disk. */
class MemoryRows : LinkRows {
    var rows: Map<String, String>? = null
    var failSave = false
    var onSave: () -> Unit = {}

    private var marked = false

    override fun present() = rows != null
    override fun unlinking() = marked
    override fun markUnlinking() { marked = true }
    override fun load(): Map<String, String>? = rows
    override fun save(rows: Map<String, String>) {
        onSave()
        check(!failSave) { "disk full" }
        this.rows = rows.toMap()
        marked = false
    }

    override fun clear() {
        rows = null
        marked = false
    }
}
