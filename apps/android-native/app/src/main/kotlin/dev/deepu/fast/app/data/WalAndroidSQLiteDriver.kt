package dev.deepu.fast.app.data

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.AndroidSQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import java.io.File

class WalAndroidSQLiteDriver : SQLiteDriver {
  override fun open(fileName: String): SQLiteConnection {
    if (fileName == ":memory:") return AndroidSQLiteDriver().open(fileName)
    val file = File(fileName)
    file.parentFile?.mkdirs()
    val params =
      SQLiteDatabase.OpenParams.Builder()
        .setOpenFlags(
          SQLiteDatabase.OPEN_READWRITE or
            SQLiteDatabase.CREATE_IF_NECESSARY or
            SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        )
        .setJournalMode("WAL")
        .build()
    return AndroidSQLiteConnection(SQLiteDatabase.openDatabase(file, params))
  }
}
