/*
 * OpenHiker - Offline Hiking Navigation
 * Copyright (C) 2024 - 2026 Dr Horst Herb
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.openhiker.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Tests [writeTextAtomically]: the file holds the new text, or it is left as it was. */
class AtomicFileWriteTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val file get() = File(folder.root, "list.json")
    private val tmp get() = File(folder.root, "list.json.tmp")

    @Test
    fun `a new file is created and an old one replaced, with no temp file left`() {
        writeTextAtomically(file, "first")
        assertEquals("first", file.readText())

        writeTextAtomically(file, "zweite Fassung: Größe")
        assertEquals("zweite Fassung: Größe", file.readText())
        assertFalse(tmp.exists())
    }

    @Test
    fun `a temp file that cannot be written throws and keeps the old content`() {
        writeTextAtomically(file, "old")
        // A directory in the temp file's place makes the write fail
        tmp.mkdir()

        val failure = runCatching { writeTextAtomically(file, "new") }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertEquals("old", file.readText())
    }

    @Test
    fun `a file that cannot be replaced throws and the temp file is removed`() {
        // A non-empty directory in the file's place makes the rename fail
        File(file, "blocker").apply { parentFile!!.mkdir(); writeText("x") }

        val failure = runCatching { writeTextAtomically(file, "new") }.exceptionOrNull()

        assertEquals("Cannot replace ${file.path}", failure?.message)
        assertTrue(failure is IOException)
        assertFalse(tmp.exists())
    }
}
