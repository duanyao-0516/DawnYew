package com.dawnyew.storage

import com.dawnyew.core.NotificationCandidate
import com.dawnyew.core.NotificationSource
import com.dawnyew.core.Sha256
import kotlinx.serialization.encodeToString

internal fun NotificationCandidate.toNotificationRow(position: Long) =
    NotificationCandidateRow(id, status.name, evidence.first().amountMinor, position, streamJson.encodeToString(this))

/** Conflicting reports retain both candidates. Their scoped movement reference has one deterministic owner. */
internal fun notificationReferenceClaims(candidates: List<NotificationCandidate>): List<NotificationReferenceClaimRow> {
    val owners = mutableMapOf<String, String>()
    for (candidate in candidates) for (e in candidate.evidence) {
        val ref = e.reference ?: continue
        if (!ref.perMovement || e.source == NotificationSource.SMS) continue
        val scope = listOf(e.profile, ref.issuer, ref.namespace, ref.accountScope, ref.digest).joinToString("\u0000")
        val key = Sha256.hex(scope.encodeToByteArray())
        owners[key] = minOf(owners[key] ?: candidate.id, candidate.id)
    }
    return owners.map { NotificationReferenceClaimRow(it.key, it.value) }.sortedBy { it.scopeKey }
}
