package com.autonomousone.messages.gateway

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory copy of the decrypted gateway secrets.
 *
 * One cache serves every [GatewayPreferences] instance. With a copy per instance, a key saved on
 * the gateway screen never reached the running service, which kept sending the old one (HTTP 401)
 * until the process was killed.
 */
internal class SecretCache {
    private val values = ConcurrentHashMap<String, String>()

    /** The cached value, else [load]. A [set] that lands while [load] runs wins over its result. */
    fun get(key: String, load: () -> String?): String? {
        values[key]?.let { return it }
        val loaded = load() ?: return values[key]
        return values.putIfAbsent(key, loaded) ?: loaded
    }

    fun set(key: String, value: String) {
        values[key] = value
    }

    fun remove(key: String) {
        values.remove(key)
    }
}
