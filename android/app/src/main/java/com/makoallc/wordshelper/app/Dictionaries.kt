package com.makoallc.wordshelper.app

import android.content.Context
import com.makoallc.wordshelper.core.DictionarySet
import com.makoallc.wordshelper.core.parseDictionaryText

/**
 * Loads the bundled per-game dictionaries from the APK assets
 * (assets/dictionaries/, copied from shared/dictionary/ at build
 * time). Parsed once, lazily, and cached for the process lifetime.
 */
object Dictionaries {

    @Volatile
    private var cached: DictionarySet? = null

    fun load(context: Context): DictionarySet {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val scrabble = loadOne(context, "dictionaries/nwl2023.txt")
            val wwf = loadOne(context, "dictionaries/wwf.txt")
            val set = DictionarySet(scrabble = scrabble, wwf = wwf)
            cached = set
            return set
        }
    }

    private fun loadOne(context: Context, path: String): List<String> {
        return try {
            val text = context.assets.open(path).bufferedReader().readText()
            parseDictionaryText(text).first
        } catch (e: Exception) {
            emptyList()
        }
    }
}
