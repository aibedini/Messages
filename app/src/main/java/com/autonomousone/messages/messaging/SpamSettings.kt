package com.autonomousone.messages.messaging

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Local storage for the spam shield's user controls. Deliberately SharedPreferences rather than a
 * Room migration: the rules are a small settings list, and a corrupt/missing rule must degrade to
 * "no custom rule", never block message ingest or a database upgrade.
 */
class SpamFilterSettings(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun level(): SpamFilterLevel {
        val stored = prefs.getString(KEY_LEVEL, null) ?: return SpamFilterLevel.NORMAL
        return SpamFilterLevel.entries.firstOrNull { it.name == stored } ?: SpamFilterLevel.NORMAL
    }

    fun setLevel(level: SpamFilterLevel) {
        prefs.edit().putString(KEY_LEVEL, level.name).commit()
    }

    fun rules(): List<SpamRule> {
        val raw = prefs.getString(KEY_RULES, null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val objectValue = array.optJSONObject(i) ?: continue
                    val type = SpamRuleType.entries
                        .firstOrNull { it.name == objectValue.optString("type") } ?: continue
                    val value = objectValue.optString("value", "")
                    val id = objectValue.optString("id").ifBlank { UUID.randomUUID().toString() }
                    add(SpamRule(id = id, type = type, value = value, enabled = objectValue.optBoolean("enabled", true)))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun addRule(type: SpamRuleType, value: String): SpamRule? {
        val clean = value.trim().take(MAX_RULE_LENGTH)
        if (type !in setOf(SpamRuleType.HAS_LINK, SpamRuleType.SHORT_CODE) && clean.isBlank()) return null
        if (rules().size >= MAX_RULES) return null
        val rule = SpamRule(id = UUID.randomUUID().toString(), type = type, value = clean)
        saveRules(rules() + rule)
        return rule
    }

    fun deleteRule(id: String) {
        saveRules(rules().filterNot { it.id == id })
    }

    fun setRuleEnabled(id: String, enabled: Boolean) {
        saveRules(rules().map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun clearRules() {
        prefs.edit().remove(KEY_RULES).commit()
    }

    /** The immutable snapshot the classifier/notification path consumes for one decision. */
    fun policy(): SpamPolicy = SpamPolicy(
        level = level(),
        rules = rules(),
        learnedSenders = SpamLearningStore(appContext).senders(),
        learnedFeatures = SpamLearningStore(appContext).features(),
    )

    private fun saveRules(rules: List<SpamRule>) {
        val array = JSONArray()
        rules.forEach { rule ->
            array.put(
                JSONObject()
                    .put("id", rule.id)
                    .put("type", rule.type.name)
                    .put("value", rule.value)
                    .put("enabled", rule.enabled)
            )
        }
        prefs.edit().putString(KEY_RULES, array.toString()).commit()
    }

    private companion object {
        const val PREFS = "spam_filter_settings"
        const val KEY_LEVEL = "level"
        const val KEY_RULES = "rules"
        const val MAX_RULES = 50
        const val MAX_RULE_LENGTH = 200
    }
}

/**
 * Learns sender patterns from conversations the user explicitly reported as spam.
 *
 * Only the sender key is stored — never a message body, URL or contact name. Exact phone/short-code
 * keys avoid sweeping a whole number range into Spam; alphanumeric IDs learn a short prefix because
 * campaign sender IDs rotate suffixes (PROMO-A, PROMO-B).
 */
class SpamLearningStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun senders(): Set<String> =
        prefs.getStringSet(KEY_SENDERS, emptySet())?.toSet() ?: emptySet()

    /** Hashed style features learned from reported message bodies; never raw text. */
    @Synchronized
    fun features(): Set<String> =
        prefs.getStringSet(KEY_FEATURES, emptySet())?.toSet() ?: emptySet()

    /**
     * Learn the sender AND the style of one message the user reported. The body is converted to
     * hashed tokens/domains before storage; the raw body is never persisted here.
     */
    @Synchronized
    fun recordExample(address: String, body: String?) {
        recordBlocked(address)
        val incoming = body?.let { SpamRules.featureKeys(it) }.orEmpty()
        if (incoming.isEmpty()) return
        val current = features().toMutableSet()
        val added = incoming.take(MAX_FEATURES_PER_EXAMPLE).filter { current.add(it) }
        if (added.isEmpty()) return
        val bounded = if (current.size > MAX_FEATURES) {
            current.drop(current.size - MAX_FEATURES).toSet()
        } else {
            current
        }
        prefs.edit().putStringSet(KEY_FEATURES, bounded).commit()
    }

    @Synchronized
    fun recordBlocked(address: String) {
        val key = SpamRules.learnedKey(address) ?: return
        val current = senders().toMutableSet()
        if (!current.add(key)) return
        // Bounded: learning must not grow forever. Set order is not significant; the cap only keeps
        // the stored snapshot small.
        val bounded = if (current.size > MAX_SENDERS) {
            current.drop(current.size - MAX_SENDERS).toSet()
        } else {
            current
        }
        prefs.edit().putStringSet(KEY_SENDERS, bounded).commit()
    }

    @Synchronized
    fun forget(address: String) {
        val key = SpamRules.learnedKey(address) ?: return
        val current = senders().toMutableSet()
        if (current.remove(key)) {
            prefs.edit().putStringSet(KEY_SENDERS, current).commit()
        }
    }

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_SENDERS).remove(KEY_FEATURES).commit()
    }

    private companion object {
        const val PREFS = "spam_learning"
        const val KEY_SENDERS = "learned_senders"
        const val KEY_FEATURES = "learned_features"
        const val MAX_SENDERS = 200
        const val MAX_FEATURES = 300
        const val MAX_FEATURES_PER_EXAMPLE = 12
    }
}
