package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.daemon.files.AnswerFile
import io.yamsergey.dta.protocol.answers.AnswerFit
import io.yamsergey.dta.protocol.answers.FileTarget
import kotlinx.serialization.json.JsonObject

/** The answer of an [AnswerFit] operation written whole to a file through the one answer-file writer. */
object AnswerFitFile {
    /** The whole answer as JSON Lines: a header line (everything but the lists), then one line per item (`{"<list>": item}` when there are several lists). */
    fun write(files: AnswerFile, path: String?, op: String, header: JsonObject, answer: JsonObject, spec: AnswerFit.Spec): FileTarget {
        val lists = spec.keys.filter { answer[it] != null }
        val head = JsonObject(header + answer.filterKeys { it !in lists })
        val items = lists.asSequence().flatMap { key ->
            AnswerFit.itemsOf(answer[key]).asSequence().map { item -> if (lists.size == 1) item else JsonObject(mapOf(key to item)) }
        }
        return files.writeLines(path, op, head, items)
    }
}
