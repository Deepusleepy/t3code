package dev.deepu.fast.core

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlin.test.Test
import kotlin.test.assertEquals

class BuildTest {
  @Test
  fun bundledSqliteOpensInMemory() {
    val connection = BundledSQLiteDriver().open(":memory:")
    connection.execSQL("CREATE TABLE t(x INTEGER)")
    connection.execSQL("INSERT INTO t VALUES (42)")
    val value = connection.prepare("SELECT x FROM t").use { it.step(); it.getLong(0) }
    connection.close()
    assertEquals(42L, value)
  }
}
