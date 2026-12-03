package com.dawnyew.protocol

import com.dawnyew.core.NotificationCandidate
import com.dawnyew.core.canonicalJson
import com.dawnyew.core.invalid
import kotlinx.serialization.json.*

/** The stream format has scalar rows. Keep the structured evidence in a canonical, bounded envelope. */
internal object NotificationBackupRecord {
    private val json = BackupProtocol.json
    private val longFields = setOf("amountMinor", "postedAtMillis")

    private fun evidenceNumbers(candidate: JsonObject, toWire: Boolean): JsonObject {
        val rows = candidate["evidence"] as? JsonArray ?: invalid("通知证据集合无效")
        val evidence = rows.map { row ->
            JsonObject(row.jsonObject.mapValues { (key, value) ->
                if (key !in longFields || value == JsonNull) value else {
                    val scalar = value.jsonPrimitive
                    val number = scalar.content.toLongOrNull() ?: invalid("通知证据数值无效")
                    if (toWire) JsonPrimitive(number.toString()) else JsonPrimitive(number)
                }
            })
        }
        return JsonObject(candidate + ("evidence" to JsonArray(evidence)))
    }

    fun encode(candidate: NotificationCandidate, formatVersion: Int = BackupProtocol.CURRENT_VERSION): JsonObject {
        if (formatVersion < 4 && candidate.evidence.any { it.orderPlatform != null || it.orderReference != null || it.orderAccountScope != null })
            invalid("旧版备份含不受支持的待扣订单身份")
        val body = evidenceNumbers(json.encodeToJsonElement(candidate).jsonObject, toWire = true)
        return buildJsonObject { put("id", candidate.id); put("payload", canonicalJson(body)) }
    }

    fun decode(record: JsonObject, formatVersion: Int = BackupProtocol.CURRENT_VERSION): NotificationCandidate {
        val raw = record.getValue("payload").jsonPrimitive.content
        // The deepest valid structure is candidate -> evidence array -> evidence -> reference.
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in raw) {
            if (escaped) escaped = false
            else if (quoted && char == '\\') escaped = true
            else if (char == '"') quoted = !quoted
            else if (!quoted && (char == '{' || char == '[')) {
                if (++depth > 5) invalid("通知备份嵌套过深")
            } else if (!quoted && (char == '}' || char == ']')) depth--
        }
        val candidate = json.decodeFromJsonElement<NotificationCandidate>(
            evidenceNumbers(json.parseToJsonElement(raw).jsonObject, toWire = false))
        // Also rejects omitted default values, duplicate properties and alternate numeric encodings.
        if (encode(candidate, formatVersion) != record) invalid("通知备份标识或规范字段不一致")
        return candidate
    }
}
