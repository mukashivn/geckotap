package com.android

/** Pure preferences helper and expiry presets for Settings (W51–W54, T029–T030). */
object SettingsModel {
    data class ExpiryOption(val seconds: Int, val label: String)

    val expiryOptions = listOf(
        ExpiryOption(300, "5 min"),
        ExpiryOption(600, "10 min"),
        ExpiryOption(900, "15 min"),
        ExpiryOption(1800, "30 min"),
    )

    const val SLIPPAGE_POLICY_LABEL = "0.5%"
    const val CURRENCY_LABEL = "USD"
    const val PRIVACY_STATEMENT = "No account. No custody. No tracking."

    fun formatExpiry(seconds: Int): String = when {
        seconds % 60 == 0 -> "${seconds / 60} min"
        else -> "$seconds s"
    }

    fun selectNetwork(journal: PaymentJournal, target: Network): JournalPreferences {
        journal.updatePreferences { it.copy(network = target) }
        return journal.preferences()
    }

    fun updateDefaultExpiry(journal: PaymentJournal, seconds: Int): JournalPreferences {
        journal.updatePreferences { it.copy(defaultExpirySeconds = seconds) }
        return journal.preferences()
    }

    /** Feature 002: affects new requests only; open requests keep their fixed USDC amount. */
    fun updatePricingCurrency(journal: PaymentJournal, c: FiatPricing.Currency): JournalPreferences {
        journal.updatePreferences { it.copy(pricingCurrency = c.name) }
        return journal.preferences()
    }

    fun pricingCurrency(prefs: JournalPreferences, region: String? = java.util.Locale.getDefault().country): FiatPricing.Currency =
        FiatPricing.Currency.fromCode(prefs.pricingCurrency).takeIf { it.isFiat } ?: FiatPricing.Currency.defaultFor(region)

    fun fiatEntry(prefs: JournalPreferences) = prefs.entryMode == JournalPreferences.ENTRY_FIAT

    /** Remembers the Receive entry mode (FR-003). */
    fun updateEntryMode(journal: PaymentJournal, fiat: Boolean): JournalPreferences {
        journal.updatePreferences { it.copy(entryMode = if (fiat) JournalPreferences.ENTRY_FIAT else JournalPreferences.ENTRY_USDC) }
        return journal.preferences()
    }
}
