package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.rpc.InvalidParamsException
import io.yamsergey.dta.protocol.timeline.SequenceStep
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * 077 G1 (R11, R13.5): `fields` on the timeline operations keeps the listed fields of each event or step, and always its ids
 * (an event's `id`; a step's `eventId` and `entryId`). A field that is none of theirs is refused naming the ones there are.
 */
object TimelineFields {
    private fun names(d: SerialDescriptor) = (0 until d.elementsCount).map { d.getElementName(it) }

    val EVENT_FIELDS = names(TimelineEvent.serializer().descriptor)
    val STEP_FIELDS = names(SequenceStep.serializer().descriptor)

    /** [page] (a timeline page as JSON) with only [fields] of each of its `events`. */
    fun events(page: JsonObject, fields: List<String>?): JsonObject = pick(page, "events", fields, EVENT_FIELDS, setOf("id"), "an event")

    /** [page] (a sequence page as JSON) with only [fields] of each of its `steps`. */
    fun steps(page: JsonObject, fields: List<String>?): JsonObject = pick(page, "steps", fields, STEP_FIELDS, setOf("eventId", "entryId"), "a step")

    private fun pick(page: JsonObject, key: String, fields: List<String>?, valid: List<String>, ids: Set<String>, what: String): JsonObject {
        if (fields == null) return page
        val unknown = fields.filter { it !in valid }
        if (unknown.isNotEmpty()) throw InvalidParamsException("fields: ${unknown.joinToString { "'$it'" }} is not a field of $what; they are ${valid.joinToString()}")
        val list = page[key] as? JsonArray ?: return page
        return JsonObject(page + (key to JsonArray(list.map { e -> JsonObject((e as JsonObject).filterKeys { it in ids || it in fields }) })))
    }
}
