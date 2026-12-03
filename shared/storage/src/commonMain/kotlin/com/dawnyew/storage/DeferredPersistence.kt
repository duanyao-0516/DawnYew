package com.dawnyew.storage

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.dawnyew.core.DeferredOrder
import com.dawnyew.core.DeferredPaymentLink
import kotlinx.serialization.encodeToString

@Entity(tableName = "deferred_orders",
    foreignKeys = [ForeignKey(entity = LedgerRow::class, parentColumns = ["id"], childColumns = ["ledgerId"], deferred = true)],
    indices = [Index("ledgerId"), Index(value = ["fingerprint"], unique = true),
        Index(value = ["platform", "accountScope", "orderReference"], unique = true)])
data class DeferredOrderRow(@PrimaryKey val id: String, val ledgerId: String, val fingerprint: String?,
    val platform: String?, val accountScope: String?, val orderReference: String?, val position: Long, val payload: String)

@Entity(tableName = "deferred_links", foreignKeys = [
    ForeignKey(entity = DeferredOrderRow::class, parentColumns = ["id"], childColumns = ["orderId"], deferred = true),
    ForeignKey(entity = EntryRow::class, parentColumns = ["id"], childColumns = ["entryId"], deferred = true),
], indices = [Index("orderId")])
data class DeferredLinkRow(@PrimaryKey val entryId: String, val orderId: String, val position: Long, val payload: String)

internal fun DeferredOrder.toRow(position: Long) =
    DeferredOrderRow(id, ledgerId, fingerprint, platform, accountScope, orderReference, position, streamJson.encodeToString(this))

internal fun DeferredPaymentLink.toRow(position: Long) =
    DeferredLinkRow(entryId, orderId, position, streamJson.encodeToString(this))
