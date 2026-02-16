package com.thiri.rescuecitizen

import android.content.Context
import kotlin.random.Random

object SosPrefs {
    private const val PREF = "rescuecitizen_prefs"
    private const val KEY_CASE_ID = "case_id_5"

    fun getOrCreateCaseId(context: Context): String {
        val sp = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val existing = sp.getString(KEY_CASE_ID, null)
        if (!existing.isNullOrBlank() && existing.length == 5) return existing

        val newId = randomId5()
        sp.edit().putString(KEY_CASE_ID, newId).apply()
        return newId
    }

    // 5 chars: A-Z0-9 (ex: "7KQ2M")
    private fun randomId5(): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return buildString(5) {
            repeat(5) { append(chars[Random.nextInt(chars.length)]) }
        }
    }
}