package io.yamsergey.dta.protocol.answers

import kotlinx.serialization.Serializable

/**
 * A file an answer was written to (077): the path as written, its size and sha256, and how many items it holds
 * when it is JSON Lines. The one shape for every file target (body, export, screen, data file, op `output`).
 */
@Serializable
data class FileTarget(val path: String, val sizeBytes: Long, val sha256: String, val items: Int? = null)
