package com.android

import android.app.Application
import java.io.File

/** One journal instance per process: the merchant and payer view models must share one lock over the same file. */
object Journals {
    @Volatile private var instance: PaymentJournal? = null

    fun get(application: Application): PaymentJournal = instance ?: synchronized(this) {
        instance ?: PaymentJournal(FileJournalStorage(File(application.noBackupFilesDir, "journal.json"))).also { instance = it }
    }
}
