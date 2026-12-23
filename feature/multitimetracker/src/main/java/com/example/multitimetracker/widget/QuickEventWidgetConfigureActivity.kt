package com.example.multitimetracker.widget

import android.content.Intent
import android.appwidget.AppWidgetManager
import android.os.Bundle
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
import com.example.multitimetracker.R
import com.example.multitimetracker.core.quickevent.DefaultQuickEventCore
import com.example.multitimetracker.core.quickevent.QuickEventTarget
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.personalhub.core.ui.HubFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class QuickEventWidgetConfigureActivity : ComponentActivity() {
    private var selected: QuickEventTarget? = null
    private lateinit var saveButton: Button
    private lateinit var resultGroup: RadioGroup
    private lateinit var emptyResults: TextView
    private var choices: List<QuickEventWidgetChoice> = emptyList()
    private var sourceDatabase: PersonalHubDatabase? = null
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (DatabaseStartupGate.blockIfNotReady(this)) return
        setResult(RESULT_CANCELED)
        val appWidgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.widget_quick_event_choose)
            textSize = 20f
        })
        val search = com.gernalix.personalhub.core.ui.HubEditText(this).apply {
            hint = getString(R.string.widget_quick_event_search)
            isSingleLine = true
            isEnabled = false
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val progress = ProgressBar(this)
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        resultGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        emptyResults = TextView(this).apply {
            text = getString(R.string.widget_quick_event_no_results)
            visibility = android.view.View.GONE
        }
        val scroller = ScrollView(this).apply {
            isFillViewport = false
            addView(resultGroup)
        }
        root.addView(scroller, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(emptyResults)
        saveButton = Button(this).apply {
            text = getString(R.string.widget_quick_event_save)
            isEnabled = false
            setOnClickListener {
                if (saving) return@setOnClickListener
                val target = selected ?: return@setOnClickListener
                val database = sourceDatabase ?: return@setOnClickListener
                saving = true
                isEnabled = false
                search.isEnabled = false
                lifecycleScope.launch {
                    try {
                        val saved = withContext(Dispatchers.IO) { saveBinding(database, appWidgetId, target) }
                        if (!saved) {
                            HubFeedback.makeText(applicationContext, getString(R.string.widget_quick_event_unavailable), Toast.LENGTH_SHORT).show()
                            selected = null
                            val (currentDatabase, availableChoices) = withContext(Dispatchers.IO) { loadChoices() }
                            sourceDatabase = currentDatabase
                            choices = availableChoices
                            renderChoices(search.text.toString())
                            return@launch
                        }
                        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
                        finish()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        HubFeedback.makeText(applicationContext, getString(R.string.widget_quick_event_save_failed), Toast.LENGTH_SHORT).show()
                    } finally {
                        saving = false
                        if (!isFinishing) {
                            saveButton.isEnabled = selected != null
                            search.isEnabled = true
                        }
                    }
                }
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
                val (database, loadedChoices) = withContext(Dispatchers.IO) { loadChoices() }
                sourceDatabase = database
                choices = loadedChoices
                search.isEnabled = true
                renderChoices(search.text.toString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyResults.setText(R.string.widget_quick_event_load_failed)
                emptyResults.visibility = android.view.View.VISIBLE
            } finally {
                progress.visibility = android.view.View.GONE
            }
        }
    }

    private fun loadChoices(): Pair<PersonalHubDatabase, List<QuickEventWidgetChoice>> = DatabaseGate.access {
        val app = applicationContext
        val database = PersonalHubDatabase.get(app)
        val (templates, macros) = DefaultQuickEventCore(app).readWidgetDefinitions()
        database to buildList {
            templates.forEach { add(QuickEventWidgetChoice(QuickEventTarget.Template(it.id), it.title, it.sortOrder)) }
            macros.forEach { add(QuickEventWidgetChoice(QuickEventTarget.Macro(it.id), it.title, it.sortOrder)) }
        }
    }

    private fun saveBinding(database: PersonalHubDatabase, appWidgetId: Int, target: QuickEventTarget): Boolean {
        val app = applicationContext
        val saved = DatabaseGate.access {
            if (PersonalHubDatabase.get(app) !== database || DefaultQuickEventCore(app).readWidgetTargetTitle(target) == null) {
                return@access false
            }
            QuickEventWidgetPrefs.save(app, appWidgetId, target)
            true
        }
        if (saved) runCatching { QuickEventWidgetProvider.updateOne(app, appWidgetId) }
        return saved
    }

    private fun renderChoices(query: String) {
        resultGroup.removeAllViews()
        if (choices.isEmpty()) {
            emptyResults.text = getString(R.string.widget_quick_event_empty)
            emptyResults.visibility = android.view.View.VISIBLE
            saveButton.isEnabled = false
            selected = null
            return
        }
        val visible = QuickEventWidgetPicker.filter(choices, query)
        selected = QuickEventWidgetPicker.visibleSelection(selected, visible)
        emptyResults.text = getString(R.string.widget_quick_event_no_results)
        emptyResults.visibility = if (visible.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        visible.forEach { choice ->
            resultGroup.addView(RadioButton(this).apply {
                id = ViewGroup.generateViewId()
                text = choice.title.ifBlank { getString(R.string.widget_quick_event_untitled) }
                isChecked = selected == choice.target
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        selected = choice.target
                        saveButton.isEnabled = !saving
                    }
                }
            })
        }
        saveButton.isEnabled = !saving && selected != null
    }
}
