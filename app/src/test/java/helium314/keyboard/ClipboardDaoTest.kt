// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.database.ClipboardDao
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ClipboardDaoTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun deletedEntriesStayDeletedUntilCopiedAgain() {
        val dao = ClipboardDao.getInstance(context)!!
        dao.clearNonPinned()
        val copiedAt = System.currentTimeMillis() - 1000
        dao.addClip(copiedAt, false, "first")
        dao.addClip(copiedAt, true, "pinned")
        fun texts() = dao.getAll().map { it.text }.toSet()
        fun id(text: String) = dao.getAll().first { it.text == text }.id

        dao.deleteClip(-1)
        assertEquals(setOf("first", "pinned"), texts())

        dao.deleteClip(id("pinned"))
        dao.deleteClip(id("first"))
        assertEquals(emptySet<String>(), texts())

        dao.addClip(copiedAt, false, "first")
        assertEquals(emptySet<String>(), texts())

        dao.addClip(System.currentTimeMillis() + 1000, false, "first")
        assertEquals(setOf("first"), texts())
    }
}
