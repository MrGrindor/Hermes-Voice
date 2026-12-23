package com.hermesvoice

import android.content.SharedPreferences

/** In-memory preferences; [commits] counts the edits applied, i.e. the states others could see. */
internal class FakePreferences : SharedPreferences {
    private val values = HashMap<String, Any?>()
    var commits = 0
        private set

    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? = error("not used")
    override fun getInt(key: String, defValue: Int): Int = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long): Long = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
    override fun contains(key: String): Boolean = key in values
    override fun edit(): SharedPreferences.Editor = Edit()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private inner class Edit : SharedPreferences.Editor {
        private val changes = ArrayList<() -> Unit>()

        private fun change(block: () -> Unit): SharedPreferences.Editor = apply<Edit> { changes.add(block) }

        override fun putString(key: String, value: String?) = change { values[key] = value }
        override fun putStringSet(key: String, v: Set<String>?) = change { values[key] = v }
        override fun putInt(key: String, value: Int) = change { values[key] = value }
        override fun putLong(key: String, value: Long) = change { values[key] = value }
        override fun putFloat(key: String, value: Float) = change { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) = change { values[key] = value }
        override fun remove(key: String) = change { values.remove(key) }
        override fun clear() = change { values.clear() }
        override fun commit(): Boolean {
            changes.forEach { it() }
            commits++
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
