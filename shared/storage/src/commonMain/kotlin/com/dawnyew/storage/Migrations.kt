package com.dawnyew.storage

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.dawnyew.core.Category
import com.dawnyew.core.Direction
import com.dawnyew.core.validateId
import kotlin.uuid.Uuid
import kotlinx.serialization.json.*

/** Preserve all v1 business rows; invalid or duplicate durable command IDs abort the transaction. */
internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(connection: SQLiteConnection) {
        connection.prepare("SELECT payload FROM entries").use { statement ->
            while (statement.step()) {
                val value = Json.parseToJsonElement(statement.getText(0)).jsonObject.getValue("creationOperationId").jsonPrimitive
                require(value.isString) { "Invalid creation operation ID in v1 database" }
                validateId(value.content)
            }
        }
        connection.execSQL("ALTER TABLE entries ADD COLUMN creationOperationId TEXT NOT NULL DEFAULT ''")
        connection.execSQL("UPDATE entries SET creationOperationId = json_extract(payload, '$.creationOperationId')")
        connection.execSQL("CREATE UNIQUE INDEX index_entries_creationOperationId ON entries (creationOperationId)")
    }
}


internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE ledgers ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
        connection.execSQL("UPDATE ledgers SET archived = json_extract(payload, '$.archived')")
        connection.execSQL("ALTER TABLE entries ADD COLUMN noteSearch TEXT NOT NULL DEFAULT ''")
        connection.prepare("SELECT id, payload FROM entries").use { rows ->
            connection.prepare("UPDATE entries SET noteSearch = ? WHERE id = ?").use { update ->
                while (rows.step()) {
                    val note = Json.parseToJsonElement(rows.getText(1)).jsonObject.getValue("note").jsonPrimitive
                    require(note.isString)
                    update.bindText(1, com.dawnyew.core.literalSearchKey(note.content)); update.bindText(2, rows.getText(0)); update.step(); update.reset()
                }
            }
        }
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("CREATE TABLE notification_candidates (id TEXT NOT NULL PRIMARY KEY,status TEXT NOT NULL,amountMinor INTEGER NOT NULL,position INTEGER NOT NULL,payload TEXT NOT NULL)")
        connection.execSQL("CREATE INDEX index_notification_candidates_status_amountMinor ON notification_candidates(status,amountMinor)")
        connection.execSQL("CREATE TABLE notification_reference_claims (scopeKey TEXT NOT NULL PRIMARY KEY,candidateId TEXT NOT NULL)")
        installConstraints(connection, setOf("notification_candidates"))
    }
}

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""CREATE TABLE deferred_orders (id TEXT NOT NULL PRIMARY KEY, ledgerId TEXT NOT NULL,
            fingerprint TEXT, platform TEXT, accountScope TEXT, orderReference TEXT, position INTEGER NOT NULL,
            payload TEXT NOT NULL, FOREIGN KEY(ledgerId) REFERENCES ledgers(id) DEFERRABLE INITIALLY DEFERRED)""")
        connection.execSQL("CREATE INDEX index_deferred_orders_ledgerId ON deferred_orders(ledgerId)")
        connection.execSQL("CREATE UNIQUE INDEX index_deferred_orders_fingerprint ON deferred_orders(fingerprint)")
        connection.execSQL("CREATE UNIQUE INDEX index_deferred_orders_platform_accountScope_orderReference ON deferred_orders(platform,accountScope,orderReference)")
        connection.execSQL("""CREATE TABLE deferred_links (entryId TEXT NOT NULL PRIMARY KEY, orderId TEXT NOT NULL,
            position INTEGER NOT NULL, payload TEXT NOT NULL,
            FOREIGN KEY(orderId) REFERENCES deferred_orders(id) DEFERRABLE INITIALLY DEFERRED,
            FOREIGN KEY(entryId) REFERENCES entries(id) DEFERRABLE INITIALLY DEFERRED)""")
        connection.execSQL("CREATE INDEX index_deferred_links_orderId ON deferred_links(orderId)")
        installConstraints(connection, setOf("deferred_orders", "deferred_links"))
    }
}

/** A user who later disables, renames or removes this category keeps that choice on every subsequent open. */
internal val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(connection: SQLiteConnection) {
        val missing = connection.prepare("""
            SELECT l.id, COALESCE(MAX(json_extract(c.payload, '$.sortOrder')), -1) + 1
            FROM ledgers l LEFT JOIN categories c ON c.ledgerId = l.id AND c.direction = 'EXPENSE'
            GROUP BY l.id
            HAVING COUNT(CASE WHEN c.normalizedName = '零食' THEN 1 END) = 0
            ORDER BY l.position
        """).use { rows ->
            buildList {
                while (rows.step()) {
                    val sortOrder = rows.getLong(1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    add(Category(Uuid.random().toString(), rows.getText(0), Direction.EXPENSE, "零食", sortOrder = sortOrder))
                }
            }
        }
        if (missing.isEmpty()) return
        var position = connection.prepare("SELECT COALESCE(MAX(position), -1) + 1 FROM categories").use {
            check(it.step())
            it.getLong(0)
        }
        connection.prepare("INSERT INTO categories (id,ledgerId,direction,normalizedName,position,payload) VALUES (?,?,?,?,?,?)").use { insert ->
            for (category in missing) {
                insert.bindText(1, category.id)
                insert.bindText(2, category.ledgerId)
                insert.bindText(3, category.direction.name)
                insert.bindText(4, category.name)
                insert.bindLong(5, position++)
                insert.bindText(6, streamJson.encodeToString(category))
                insert.step()
                insert.reset()
            }
        }
        connection.execSQL("UPDATE metadata SET contentVersion = contentVersion + 1")
    }
}
