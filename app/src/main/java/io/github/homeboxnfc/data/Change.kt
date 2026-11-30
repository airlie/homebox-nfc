package io.github.homeboxnfc.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * One queued update to a Homebox entity. Changes are stored on the phone and sent in order
 * when Homebox is reachable. Each one is idempotent (it says what the end state should be,
 * not what to toggle), so sending it twice after a dropped connection is harmless.
 */
data class Change(
    val id: Long,
    /** Homebox address the change was made against. */
    val server: String,
    val entityId: String,
    val entityName: String,
    /** Human-readable, e.g. "Moved to Garage › Shelf 2". */
    val summary: String,
    val createdAt: Long,
    /** Move the entity under this parent (a location, or a container item). */
    val parentId: String? = null,
    /** Add this Homebox tag (by name; created if missing). */
    val addTag: String? = null,
    /** Custom text fields to set. */
    val setFields: Map<String, String> = emptyMap(),
    /** Custom text fields to set only if they're currently empty. */
    val setFieldsIfEmpty: Map<String, String> = emptyMap(),
    /** Remove this Homebox tag (by name), e.g. NFC Tagged after the tag was erased. */
    val removeTag: String? = null,
    /** Custom fields to delete, but only while they still hold the given value (e.g. this tag's UID). */
    val clearFieldsIf: Map<String, String> = emptyMap(),
    /** Put this at the start of the name, unless it's already there. */
    val namePrefix: String? = null,
    /** Archive the entry (Homebox hides archived items from its lists). */
    val archive: Boolean = false,
    /** Record it as sold/given away: Sold to, and Sold date (yyyy-mm-dd). */
    val soldTo: String? = null,
    val soldDate: String? = null,
    /**
     * Added offline: create this item first (named [entityName], inside [parentId]). The value is
     * the ID of its NFC tag, which also finds the item if an earlier attempt already created it.
     * Until then [entityId] is a placeholder ([HomeboxStore.pendingId]).
     */
    val createUid: String? = null,
    /** Creating it online failed with a dropped connection, so Homebox may already have it under its name. */
    val checkLostCreate: Boolean = false,
    /** A photo (file on the phone) to upload once the item exists. */
    val photoPath: String? = null,
    /** Set when Homebox refused the change; it stays here until retried or discarded. */
    val error: String? = null,
) {
    /** Whether sending this would change anything. */
    val isEmpty: Boolean
        get() = parentId == null && addTag == null && setFields.isEmpty() && setFieldsIfEmpty.isEmpty() &&
            removeTag == null && clearFieldsIf.isEmpty() && namePrefix == null && !archive && soldTo == null &&
            createUid == null

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("server", server)
        .put("entityId", entityId)
        .put("entityName", entityName)
        .put("summary", summary)
        .put("createdAt", createdAt)
        .putOpt("parentId", parentId)
        .putOpt("addTag", addTag)
        .put("setFields", JSONObject(setFields as Map<*, *>))
        .put("setFieldsIfEmpty", JSONObject(setFieldsIfEmpty as Map<*, *>))
        .putOpt("removeTag", removeTag)
        .put("clearFieldsIf", JSONObject(clearFieldsIf as Map<*, *>))
        .putOpt("namePrefix", namePrefix)
        .put("archive", archive)
        .putOpt("soldTo", soldTo)
        .putOpt("soldDate", soldDate)
        .putOpt("createUid", createUid)
        .put("checkLostCreate", checkLostCreate)
        .putOpt("photoPath", photoPath)
        .putOpt("error", error)

    companion object {
        fun fromJson(o: JSONObject) = Change(
            id = o.getLong("id"),
            server = o.optString("server"),
            entityId = o.getString("entityId"),
            entityName = o.optString("entityName"),
            summary = o.optString("summary"),
            createdAt = o.optLong("createdAt"),
            parentId = o.optString("parentId").ifBlank { null },
            addTag = o.optString("addTag").ifBlank { null },
            setFields = o.optJSONObject("setFields").toStringMap(),
            setFieldsIfEmpty = o.optJSONObject("setFieldsIfEmpty").toStringMap(),
            removeTag = o.optString("removeTag").ifBlank { null },
            clearFieldsIf = o.optJSONObject("clearFieldsIf").toStringMap(),
            namePrefix = o.optString("namePrefix").ifEmpty { null },
            archive = o.optBoolean("archive"),
            soldTo = o.optString("soldTo").ifBlank { null },
            soldDate = o.optString("soldDate").ifBlank { null },
            createUid = o.optString("createUid").ifBlank { null },
            checkLostCreate = o.optBoolean("checkLostCreate"),
            photoPath = o.optString("photoPath").ifBlank { null },
            error = o.optString("error").ifBlank { null },
        )

        fun listToJson(list: List<Change>): String = JSONArray(list.map { it.toJson() }).toString()

        fun listFromJson(s: String): List<Change> = try {
            val a = JSONArray(s)
            (0 until a.length()).map { fromJson(a.getJSONObject(it)) }
        } catch (e: Exception) {
            emptyList()
        }

        private fun JSONObject?.toStringMap(): Map<String, String> {
            if (this == null) return emptyMap()
            return keys().asSequence().associateWith { optString(it) }
        }
    }
}
