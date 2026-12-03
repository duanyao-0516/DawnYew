package com.dawnyew.presentation

/** Unconfirmed screenshot evidence. Account and order identifiers are SHA-256 digests. */
data class DeferredCaptureDraft(
    val fingerprint: String,
    val expectedMinor: Long? = null,
    val merchant: String? = null,
    val orderReference: String? = null,
    val platform: String? = null,
    val accountScope: String? = null,
    val countdown: String? = null,
    val dueDate: String? = null,
    val orderedDate: String? = null,
)
