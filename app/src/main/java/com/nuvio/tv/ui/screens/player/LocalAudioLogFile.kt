package com.nuvio.tv.ui.screens.player

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal object LocalAudioLogFile {
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private const val FILENAME = "local_audio_debug.log"

    private fun resolveFile(context: Context): File {
        val publicDir = android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS
        )
        runCatching { publicDir.mkdirs() }
        return File(publicDir, FILENAME)
    }

    fun log(context: Context, message: String) {
        try {
            val file = resolveFile(context)
            val timestamp = dateFormat.format(Date())
            file.appendText("$timestamp $message\n")
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
