package com.virtualprinter.pdf

import android.content.Context

object Prefs {
    private const val FILE_NAME = "virtual_printer_prefs"
    private const val KEY_LETTER_FORMAT = "letter_format"
    private const val KEY_SAVE_RAW = "save_raw"
    private const val KEY_PORT = "port"

    fun isLetterFormat(context: Context): Boolean {
        return context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LETTER_FORMAT, true)
    }

    fun setLetterFormat(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LETTER_FORMAT, enabled).apply()
    }

    fun isSaveRaw(context: Context): Boolean {
        return context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SAVE_RAW, true)
    }

    fun setSaveRaw(context: Context, enabled: Boolean) {
        context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SAVE_RAW, enabled).apply()
    }

    fun getPort(context: Context): Int {
        return context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_PORT, 9100)
    }
}
