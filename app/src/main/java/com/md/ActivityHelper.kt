package com.md

import android.app.Activity
import com.md.utils.ToastSingleton
import dagger.hilt.android.scopes.ActivityScoped
import java.io.File
import javax.inject.Inject

@ActivityScoped
class ActivityHelper @Inject constructor(
    val activity: Activity
) {
    fun commonActivitySetup() {
        val theFile = File(DbContants.getDatabasePath())
        val parentFile = File(theFile.parent)
        if (!parentFile.exists()) {
            parentFile.mkdirs()
        }

        // Init the db with this:
        DbNoteEditor.instance!!.setContext(activity)
        // TODO Convert ToastSingleton to use dagger injection.
        ToastSingleton.getInstance().context = activity

        // Run one-time FSRS migration / FSRS-6 schedule sync (fast single-pass SQLite transaction).
        val report = com.md.fsrs.FsrsMigrationRunner.migrateAll(activity)
        if (report.totalMigrated > 0) {
            android.util.Log.i("FSRS", report.toLogString())
        }
        val syncReport = com.md.fsrs.FsrsMigrationRunner.syncToFsrs6IfNeeded(activity)
        if (syncReport.totalMigrated > 0) {
            android.util.Log.i("FSRS", syncReport.toLogString())
            val msg = "FSRS-6 sync: ${syncReport.totalMigrated} notes updated" +
                    if (syncReport.totalFailed > 0) " (${syncReport.totalFailed} failed)" else ""
            ToastSingleton.getInstance().msg(msg)
        }
    }


}