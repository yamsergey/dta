package io.yamsergey.dta.daemon.answers

import io.yamsergey.dta.protocol.answers.AnswerFit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * D-219: [AnswerFit] cuts top-level lists. A list that sits inside an object of the answer (a heap comparison's `comparison.rows`)
 * is lifted to the top for the cut, and put back after it; the rest of the object stays where it was.
 */
object NestedList {
    fun lift(answer: JsonObject, parent: String, key: String, asKey: String = key): JsonObject {
        val inner = answer[parent] as? JsonObject ?: return answer
        val list = inner[key] ?: return answer
        return JsonObject(answer + (parent to JsonObject(inner - key)) + (asKey to list))
    }

    /** Back inside [parent]; an answer where [key] is no list any more (a file's item count) is left as it is. */
    fun lower(answer: JsonObject, parent: String, key: String, asKey: String = key): JsonObject {
        val inner = answer[parent] as? JsonObject ?: return answer
        val list = answer[asKey] as? JsonArray ?: return answer
        return JsonObject((answer - asKey) + (parent to JsonObject(inner + (key to list))))
    }
}
