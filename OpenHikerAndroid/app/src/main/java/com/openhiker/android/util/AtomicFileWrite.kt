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

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Replaces the content of [file] with [text], so that a failed write, a killed process
 * or a power cut leaves either the old content or the new one, never a torn or empty
 * file.
 *
 * The text is written to `<name>.tmp` next to the file, synced to the disk, and then
 * renamed over the file. Without the sync, a power cut right after the rename can leave
 * an empty file on some filesystems.
 *
 * Blocking: call it from an IO dispatcher. Callers that write the same file from several
 * coroutines must hold their own lock, since they all share the one temporary file.
 *
 * @param file The file to replace. Its folder must exist.
 * @param text The new content, written as UTF-8.
 * @throws IOException If the temporary file cannot be written or cannot be renamed over
 *   [file]. [file] is then unchanged.
 */
internal fun writeTextAtomically(file: File, text: String) {
    val tmp = File(file.parentFile, "${file.name}.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(text.toByteArray())
        out.fd.sync()
    }
    if (!tmp.renameTo(file)) {
        tmp.delete()
        throw IOException("Cannot replace ${file.path}")
    }
}
