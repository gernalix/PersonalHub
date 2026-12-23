package com.gernalix.sostanze.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.HubEditText
import com.gernalix.personalhub.core.ui.HubFeedback
import com.gernalix.sostanze.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SubstancesWidgetConfigureActivity : ComponentActivity() {
    private var selected: Long? = null
    private var selectionKnown = false
    private lateinit var saveButton: Button
    private lateinit var resultGroup: RadioGroup
    private lateinit var emptyResults: TextView
    private lateinit var search: HubEditText
    private var choices: List<SubstancesWidgetChoice>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        selectionKnown = savedInstanceState?.containsKey(STATE_SELECTED) == true
        selected = savedInstanceState?.getLong(STATE_SELECTED)?.takeIf { it > 0 }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.widget_substances_choose)
            textSize = 20f
        })
        search = HubEditText(this).apply {
            hint = getString(R.string.widget_substances_search)
            isSingleLine = true
            isEnabled = false
            setText(savedInstanceState?.getString(STATE_QUERY).orEmpty())
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        emptyResults = TextView(this).apply {
            visibility = View.GONE
        }
        val scroller = ScrollView(this).apply {
            isFillViewport = false
            addView(resultGroup)
        }
        root.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val loading = ProgressBar(this)
        root.addView(loading, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(emptyResults)
        saveButton = Button(this).apply {
            text = getString(R.string.widget_substances_save)
            isEnabled = false
            setOnClickListener {
                val substanceId = selected ?: return@setOnClickListener
                saveChoice(appWidgetId, substanceId)
            }
        }
        root.addView(saveButton)
        // These platform-view pickers also run under enforced edge-to-edge.
        // Preserve their existing spacing while keeping controls outside system UI.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(32 + safe.left, 32 + safe.top, 32 + safe.right, 32 + safe.bottom)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderChoices(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        lifecycleScope.launch {
            try {
                val (configured, available) = withContext(Dispatchers.IO) {
                    SubstancesWidgetPrefs.read(applicationContext, appWidgetId) to
                        SubstancesWidgetPicker.choices(PersonalHubDatabase.get(applicationContext).dao().allSubstances())
                }
                if (!selectionKnown) selected = configured
                selectionKnown = true
                choices = available
                search.isEnabled = true
                renderChoices(search.text.toString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyResults.setText(R.string.widget_substances_configure_failed)
                emptyResults.visibility = View.VISIBLE
            } finally {
                loading.visibility = View.GONE
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::search.isInitialized) outState.putString(STATE_QUERY, search.text.toString())
        if (selectionKnown) outState.putLong(STATE_SELECTED, selected ?: 0L)
    }

    private fun saveChoice(appWidgetId: Int, substanceId: Long) {
        saveButton.isEnabled = false
        search.isEnabled = false
        for (index in 0 until resultGroup.childCount) resultGroup.getChildAt(index).isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    SubstancesWidgetPrefs.save(applicationContext, appWidgetId, substanceId)
                    try {
                        SubstancesWidgetProvider.updateOne(applicationContext, appWidgetId)
                    } catch (error: Exception) {
                        Log.w("SubstancesWidget", "Configuration saved; widget refresh failed", error)
                    }
                }
                setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
                finish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                HubFeedback.makeText(this@SubstancesWidgetConfigureActivity,
                    getString(R.string.widget_substances_configure_failed), Toast.LENGTH_SHORT).show()
                search.isEnabled = true
                renderChoices(search.text.toString())
            }
        }
    }

    private fun renderChoices(query: String) {
        val choices = choices ?: return
        resultGroup.removeAllViews()
        if (choices.isEmpty()) {
            emptyResults.text = getString(R.string.widget_substances_empty)
            emptyResults.visibility = View.VISIBLE
            saveButton.isEnabled = false
            selected = null
            return
        }
        val visible = SubstancesWidgetPicker.filter(choices, query)
        selected = SubstancesWidgetPicker.visibleSelection(selected, visible)
        emptyResults.text = getString(R.string.widget_substances_no_results)
        emptyResults.visibility = if (visible.isEmpty()) View.VISIBLE else View.GONE
        visible.forEach { choice ->
            resultGroup.addView(RadioButton(this).apply {
                id = ViewGroup.generateViewId()
                text = choice.title.ifBlank { getString(R.string.widget_substances_untitled) }
                isChecked = selected == choice.substanceId
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        selected = choice.substanceId
                        saveButton.isEnabled = true
                    }
                }
            })
        }
        saveButton.isEnabled = selected != null
    }

    private companion object {
        const val STATE_QUERY = "substances-widget-query"
        const val STATE_SELECTED = "substances-widget-selection"
    }
}
