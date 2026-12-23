package com.gernalix.personalhub;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.OpenableColumns;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileNotFoundException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Android/Java only: the separate test-package process cannot load target APK libraries. */
public final class RestoreUiFixtureProvider extends ContentProvider {
    private static final String APP = "com.gernalix.personalhub.qa17";
    private volatile Uri source;
    private volatile CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger opens = new AtomicInteger();

    private void guard() {
        Context app = getContext();
        if (app == null || !app.getPackageName().equals(APP + ".test") ||
                !(Build.HARDWARE.equals("ranchu") || Build.HARDWARE.equals("goldfish"))) throw new SecurityException("Isolated emulator fixture required");
        try {
            int uid = Binder.getCallingUid();
            int target = app.getPackageManager().getApplicationInfo(APP, 0).uid;
            if (uid != app.getApplicationInfo().uid && uid != target && uid != Process.SYSTEM_UID) throw new SecurityException("Unexpected fixture caller");
        } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            throw new SecurityException("Missing isolated target");
        }
    }
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        guard();
        if (method.equals("configure")) {
            if (arg == null) throw new IllegalArgumentException("Fixture source required");
            source = Uri.parse(arg); opens.set(0); release = new CountDownLatch(1);
        } else if (method.equals("release")) release.countDown();
        else if (!method.equals("state")) throw new IllegalArgumentException("Unsupported fixture operation");
        Bundle state = new Bundle(); state.putInt("opens", opens.get()); return state;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        guard();
        if (!"/backup".equals(uri.getPath()) || !mode.equals("r") || source == null) throw new FileNotFoundException();
        final Uri inputUri = source;
        final int number = opens.incrementAndGet();
        final CountDownLatch gate = release;
        final ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createReliablePipe(); }
        catch (java.io.IOException error) { throw new FileNotFoundException("Cannot open fixture pipe"); }
        Thread writer = new Thread(() -> {
            try {
                if (number >= 2 && !gate.await(60, TimeUnit.SECONDS)) throw new java.io.IOException("Fixture was not released");
                try (InputStream input = getContext().getContentResolver().openInputStream(inputUri);
                     OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    if (input == null) throw new java.io.IOException("Missing fixture source");
                    byte[] block = new byte[65536];
                    int count;
                    while ((count = input.read(block)) >= 0) if (count > 0) output.write(block, 0, count);
                }
            } catch (Exception error) {
                // Header sniff closes its first reader before consuming the complete ZIP.
                try { pipe[1].closeWithError("Fixture stream closed"); } catch (java.io.IOException ignored) { }
            }
        }, "restore-ui-fixture");
        writer.setDaemon(true); writer.start(); return pipe[0];
    }
    @Override public String getType(Uri uri) { guard(); return "application/zip"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        guard();
        String[] columns = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) if (columns[i].equals(OpenableColumns.DISPLAY_NAME)) values[i] = "Owned restore fixture.zip";
        MatrixCursor cursor = new MatrixCursor(columns); cursor.addRow(values); return cursor;
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Immutable fixture"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("Immutable fixture"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("Immutable fixture"); }
}
