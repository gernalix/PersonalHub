package com.gernalix.personalhub

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import androidx.annotation.StringRes

private const val EXTRA_RESTART_MESSAGE = "restart_message"

internal fun restartDatabaseGraph(context: Context, @StringRes messageRes: Int) {
    val app = context.applicationContext
    try {
        app.startActivity(Intent(app, DatabaseRestartActivity::class.java)
            .putExtra(EXTRA_RESTART_MESSAGE, messageRes)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } finally {
        // The old process may still own objects from the previous mounted database.
        android.os.Process.killProcess(android.os.Process.myPid())
    }
}

/** Tiny foreground relay in its own process; no DB or feature graph is initialized here. */
class DatabaseRestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = getString(intent.getIntExtra(EXTRA_RESTART_MESSAGE, R.string.database_imported))
            setPadding(32, 64, 32, 32)
        })
        Handler(Looper.getMainLooper()).postDelayed({
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 700)
    }
}
