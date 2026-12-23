package com.gernalix.personalhub;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public class WordPulseInputDeviceTest {
    @Test public void batchedImeEditsAndSubmissionsKeepTheNextWord() {
        assumeTrue(Build.VERSION.SDK_INT >= 34);
        assumeTrue("Runs only against isolated emulator QA data",
            Build.HARDWARE.equals("ranchu") || Build.HARDWARE.equals("goldfish"));
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        assertTrue(context.getPackageName().matches("com\\.gernalix\\.personalhub\\.qa[0-9]*"));
        Activity activity = instrumentation.startActivitySync(new Intent().setClassName(
            context.getPackageName(), "com.gernalix.personalhub.shortcut.WordPulseShortcutActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

        try {
            EditText field = awaitEditor(instrumentation, activity);
            long previous = latestEntryId(context);
            instrumentation.runOnMainSync(() -> {
                assertTrue(field.requestFocus());
                android.text.Editable editable = field.getText();
                InputConnection ime = field.onCreateInputConnection(new EditorInfo());
                assertNotNull(ime);
                assertTrue(ime.beginBatchEdit());
                try {
                    assertTrue(ime.setComposingText("al", 1, null));
                    assertTrue(ime.setComposingText("alpha", 1, null));
                    assertTrue(ime.finishComposingText());
                    assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_DONE));
                    assertEquals("", field.getText().toString());
                    assertSame(editable, field.getText());

                    assertTrue(ime.commitText("betx", 1, null));
                    assertTrue(ime.deleteSurroundingText(1, 0));
                    assertTrue(ime.commitText("a", 1));
                    assertTrue(ime.commitText(" ", 1, null));
                    assertEquals("", field.getText().toString());

                    assertTrue(ime.commitText("gama", 1));
                    assertTrue(ime.replaceText(2, 2, "m", 1, null));
                    assertEquals("gamma", field.getText().toString());
                    assertEquals(3, field.getSelectionStart());
                } finally {
                    ime.endBatchEdit();
                }
            });
            assertEquals(List.of("alpha:5:0:5", "beta:5:1:4"),
                awaitSavedWords(context, previous));
        } finally {
            instrumentation.runOnMainSync(activity::finish);
        }
    }

    private static long latestEntryId(Context context) {
        try (SQLiteDatabase database = openDatabase(context);
             Cursor cursor = database.rawQuery("SELECT coalesce(max(id), 0) FROM word_entries", null)) {
            assertTrue(cursor.moveToFirst());
            return cursor.getLong(0);
        }
    }

    private static List<String> awaitSavedWords(Context context, long previous) {
        long deadline = SystemClock.uptimeMillis() + 10_000;
        List<String> words = new ArrayList<>();
        do {
            words.clear();
            try (SQLiteDatabase database = openDatabase(context);
                 Cursor cursor = database.rawQuery(
                     "SELECT original_word, inserted_character_count, deleted_character_count, final_character_count " +
                     "FROM word_entries WHERE id > ? ORDER BY id", new String[] {Long.toString(previous)})) {
                while (cursor.moveToNext()) {
                    words.add(cursor.getString(0) + ":" + cursor.getInt(1) + ":" +
                        cursor.getInt(2) + ":" + cursor.getInt(3));
                }
            }
            if (words.size() >= 2) return words;
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        return words;
    }

    private static SQLiteDatabase openDatabase(Context context) {
        return SQLiteDatabase.openDatabase(context.getDatabasePath("personalhub.db").getPath(),
            null, SQLiteDatabase.OPEN_READONLY);
    }

    private static EditText awaitEditor(Instrumentation instrumentation, Activity activity) {
        EditText[] result = new EditText[1];
        long deadline = SystemClock.uptimeMillis() + 10_000;
        do {
            instrumentation.runOnMainSync(() -> result[0] = findEditor(activity.getWindow().getDecorView()));
            if (result[0] != null) return result[0];
            SystemClock.sleep(50);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("WordPulse editor was not attached");
    }

    private static EditText findEditor(View view) {
        if (view instanceof EditText && view.isShown()) return (EditText) view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                EditText editor = findEditor(group.getChildAt(index));
                if (editor != null) return editor;
            }
        }
        return null;
    }
}
