package com.wordpulse.app.ui

import android.content.Context
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.TextAttribute
import android.widget.EditText
import com.wordpulse.app.domain.CaptureTextValue
import com.wordpulse.app.domain.CaptureWordPolicy

/** The native editable buffer owns IME edits; recomposition never feeds stale text back to it. */
internal class CaptureEditText(context: Context) : EditText(context) {
    var onValueChange: ((CaptureTextValue) -> Unit)? = null
    var onSubmit: (() -> Unit)? = null
    private var applyingModel = false
    private var imeDepth = 0
    private var textChangeDepth = 0
    private var textChanged = true
    private var lastPublished: CaptureTextValue? = null
    private var binding: (((CaptureTextValue) -> Unit) -> (() -> Unit))? = null
    private var removeBinding: (() -> Unit)? = null

    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_FORCE_ASCII
        filters = arrayOf(InputFilter { source, start, end, dest, dstart, dend ->
            // The existing buffer is valid. Only the incoming range can invalidate this edit.
            if (applyingModel || CaptureWordPolicy.isValidFieldText(source, start, end)) null else {
                val incoming = source.subSequence(start, end).toString()
                onValueChange?.invoke(CaptureTextValue(incoming))
                // Pasting or composing may deliver several letters and a forbidden character together.
                incoming.filter { it in 'a'..'z' }.ifEmpty { dest.subSequence(dstart, dend) }
            }
        })
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                textChangeDepth++
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                textChangeDepth--
                textChanged = true
                publishValue()
            }
        })
        setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_SPACE || code == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) submit()
                true
            } else false
        }
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else false
        }
    }

    // The visible-password IME type suppresses keyboard suggestions for word capture.
    override fun getAutofillType(): Int = AUTOFILL_TYPE_NONE

    private fun publishValue() {
        if (applyingModel || imeDepth != 0 || textChangeDepth != 0) return
        val onChange = onValueChange ?: return
        val editable = text ?: return
        val previous = lastPublished
        val draft = if (textChanged || previous == null) editable.toString() else previous.text
        val start = selectionStart.coerceAtLeast(0)
        val end = selectionEnd.coerceAtLeast(0)
        val composingStart = BaseInputConnection.getComposingSpanStart(editable)
        val composingEnd = BaseInputConnection.getComposingSpanEnd(editable)
        val hasComposition = composingStart >= 0 && composingEnd >= 0
        val compositionStart = composingStart.takeIf { hasComposition }
        val compositionEnd = composingEnd.takeIf { hasComposition }
        textChanged = false
        if (previous != null && draft == previous.text &&
            start == previous.selectionStart && end == previous.selectionEnd &&
            compositionStart == previous.compositionStart && compositionEnd == previous.compositionEnd
        ) return
        val value = CaptureTextValue(draft, start, end, compositionStart, compositionEnd)
        lastPublished = value
        onChange(value)
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        publishValue()
    }

    fun bind(bindCaptureField: ((CaptureTextValue) -> Unit) -> (() -> Unit)) {
        if (binding == bindCaptureField) return
        unbind()
        binding = bindCaptureField
        removeBinding = bindCaptureField(::applyModel)
    }

    fun unbind() {
        removeBinding?.invoke()
        removeBinding = null
        binding = null
    }

    private fun applyModel(value: CaptureTextValue) {
        val editable = text ?: return
        applyingModel = true
        try {
            // Keep the same Editable and input connection while resetting the word.
            BaseInputConnection.removeComposingSpans(editable)
            if (!value.text.contentEquals(editable)) editable.replace(0, editable.length, value.text)
            val start = value.selectionStart.coerceIn(0, editable.length)
            val end = value.selectionEnd.coerceIn(0, editable.length)
            if (selectionStart != start || selectionEnd != end) setSelection(start, end)
            lastPublished = CaptureTextValue(value.text, start, end)
            textChanged = false
        } finally {
            applyingModel = false
        }
    }

    private fun submit() {
        publishValue()
        onSubmit?.invoke()
    }

    private inline fun imeEdit(block: () -> Boolean): Boolean {
        imeDepth++
        try {
            return block()
        } finally {
            imeDepth--
            publishValue()
        }
    }

    private inline fun commitOrSubmit(text: CharSequence?, commit: () -> Boolean): Boolean {
        if (text?.length == 1 && text[0] == ' ') {
            submit()
            return true
        }
        if (!text.isNullOrEmpty() && text.none { it in 'a'..'z' }) {
            // Do not collapse the selection or finish a composing span for an ignored keystroke.
            onValueChange?.invoke(CaptureTextValue(text.toString()))
            return true
        }
        return imeEdit(commit)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val target = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(target, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                commitOrSubmit(text) { super.commitText(text, newCursorPosition) }
            override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                commitOrSubmit(text) { super.commitText(text, newCursorPosition, textAttribute) }
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
                imeEdit { super.setComposingText(text, newCursorPosition) }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                imeEdit { super.setComposingText(text, newCursorPosition, textAttribute) }
            override fun setComposingRegion(start: Int, end: Int): Boolean = imeEdit { super.setComposingRegion(start, end) }
            override fun setComposingRegion(start: Int, end: Int, textAttribute: TextAttribute?): Boolean =
                imeEdit { super.setComposingRegion(start, end, textAttribute) }
            override fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                imeEdit { super.replaceText(start, end, text, newCursorPosition, textAttribute) }
            override fun finishComposingText(): Boolean = imeEdit { super.finishComposingText() }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                imeEdit { super.deleteSurroundingText(beforeLength, afterLength) }
            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
                imeEdit { super.deleteSurroundingTextInCodePoints(beforeLength, afterLength) }
            override fun setSelection(start: Int, end: Int): Boolean = imeEdit { super.setSelection(start, end) }
        }
    }
}
