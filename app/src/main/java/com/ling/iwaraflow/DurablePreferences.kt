package com.ling.iwaraflow

import android.content.SharedPreferences

/** Migration and upload checkpoints must report a failed disk write to the caller.
 * SharedPreferences.edit(commit = true) from KTX discards that result. */
internal inline fun SharedPreferences.commitChanges(changes: SharedPreferences.Editor.() -> Unit): Boolean =
    edit().apply(changes).commit()
