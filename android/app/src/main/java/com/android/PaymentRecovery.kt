package com.android

import kotlinx.coroutines.CancellationException

/** Chain status of one signature: [failed] = executed with an error; [confirmation] = processed | confirmed | finalized. */
class SigStatus(val failed: Boolean, val confirmation: String?)

/**
 * Read-only chain lookups. There is deliberately no send, sign or build here: recovery of a payment whose outcome is
 * unknown can only look, never act (FR-017).
 */
interface ChainLookup {
    suspend fun status(signature: String): SigStatus?
    suspend fun blockHeight(): Long
}

/** Restart and foreground recovery of payer attempts. Pure logic plus read-only polling; unit tested. */
object PaymentRecovery {
    const val LOOKUP_TRIES = 60
    private const val BASE_DELAY_MS = 1_000L
    private const val MAX_DELAY_MS = 4_000L
    private const val STEPS_PER_DOUBLING = 8

    enum class Landing { LANDED, FAILED_ONCHAIN, EXPIRED, UNKNOWN }

    /**
     * Attempts that must be looked up, never re-signed or re-sent: sent or ambiguous ones, plus signed ones that never recorded
     * a send result (the app may have died between signing and the send result, so the payment may be on the network).
     */
    fun pending(attempts: List<JournalAttempt>): List<JournalAttempt> = attempts.filter {
        it.signature != null && it.invoiceId.isNotEmpty() &&
            (it.state == AttemptState.SUBMITTED || it.state == AttemptState.UNKNOWN || it.state == AttemptState.SIGNING)
    }

    /** A signed attempt without a recorded send result is ambiguous: mark it UNKNOWN before looking it up. */
    fun toAmbiguous(a: JournalAttempt, nowMs: Long): JournalAttempt =
        if (a.state == AttemptState.SIGNING) a.copy(state = AttemptState.UNKNOWN, updatedAtMs = nowMs) else a

    /** Poll delay: 1 s, doubling every [STEPS_PER_DOUBLING] polls, capped at 4 s. */
    fun backoffMs(poll: Int): Long = (BASE_DELAY_MS shl (poll / STEPS_PER_DOUBLING).coerceAtMost(2)).coerceAtMost(MAX_DELAY_MS)

    /**
     * Polls until the signature lands, fails on chain, or its blockhash can no longer land.
     * Lookup errors are retried; running out of tries is UNKNOWN (never "failed"). EXPIRED is only concluded after one more
     * status lookup past the last valid block height, so a payment that landed in the last block is not reported as lost.
     */
    suspend fun awaitLanding(
        lookup: ChainLookup, clock: Clock, signature: String, lastValidBlockHeight: Long?, tries: Int = LOOKUP_TRIES,
        rebroadcast: (suspend () -> Unit)? = null,
    ): Landing {
        repeat(tries) { poll ->
            try {
                val st = lookup.status(signature)
                if (st != null) {
                    if (st.failed) return Landing.FAILED_ONCHAIN
                    if (st.confirmation == "confirmed" || st.confirmation == "finalized") return Landing.LANDED
                } else if (lastValidBlockHeight != null) {
                    val h = lookup.blockHeight()
                    if (h <= lastValidBlockHeight) {
                        // Not seen yet and still valid: re-broadcast the SAME signed bytes (same signature, so it can land at most once).
                        // RPC nodes drop transactions under load; this is how wallets keep a valid transaction alive. Never re-signed.
                        if (rebroadcast != null) try { rebroadcast() } catch (e: CancellationException) { throw e } catch (e: Exception) { /* lookup decides */ }
                    } else {
                        val last = lookup.status(signature)
                        return when {
                            last == null -> Landing.EXPIRED
                            last.failed -> Landing.FAILED_ONCHAIN
                            last.confirmation == "confirmed" || last.confirmation == "finalized" -> Landing.LANDED
                            else -> Landing.UNKNOWN
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Transient lookup failure: try again, never conclude anything from it.
            }
            clock.delay(backoffMs(poll))
        }
        return Landing.UNKNOWN
    }

    /** Terminal or waiting screen for a lookup result; null = continue to server verification. */
    fun failureFor(l: Landing): FailureKind? = when (l) {
        Landing.LANDED -> null
        Landing.FAILED_ONCHAIN -> FailureKind.FAILED_ONCHAIN
        Landing.EXPIRED -> FailureKind.SIGNATURE_EXPIRED
        Landing.UNKNOWN -> FailureKind.UNKNOWN_STATUS
    }

    /** Journal state after a lookup: only EXPIRED and FAILED_ONCHAIN are final; UNKNOWN stays unresolved so it is checked again. */
    fun journalStateFor(l: Landing, current: AttemptState): AttemptState = when (l) {
        Landing.FAILED_ONCHAIN, Landing.EXPIRED -> AttemptState.FAILED
        Landing.LANDED, Landing.UNKNOWN -> current
    }

    /** FR-018: what the payer is told about a flagged receipt. Null = nothing unusual. */
    fun flagNote(r: JournalReceipt): String? = when {
        r.duplicate -> "This payment was recorded as a duplicate of an earlier payment for the same request. The merchant has to reconcile it manually."
        r.late -> "This payment arrived after the request expired. It is recorded and the merchant has to reconcile it manually."
        r.timingUnknown -> "The network did not report when this payment landed. It is recorded and the merchant has to reconcile it manually."
        else -> null
    }
}
