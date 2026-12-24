package com.gernalix.personalhub;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.InputDevice;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

/** Tests the frozen minified APK using only Android framework APIs and Java JUnit. */
public class FinalArtifactFrameworkTest {
    private FinalArtifactInstrumentation ins;
    private Context context;
    private UiAutomation ui;
    @org.junit.Before public void requireFrameworkRunner() {
        org.junit.Assume.assumeTrue("Requires the explicit framework runner",FinalArtifactInstrumentation.active!=null);
        ins=FinalArtifactInstrumentation.active;context=ins.getTargetContext();ui=ins.getUiAutomation();
        AccessibilityServiceInfo info=ui.getServiceInfo();info.flags|=AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;ui.setServiceInfo(info);
    }
    private String phase="startup";
    private interface Match { boolean accepts(AccessibilityNodeInfo n); }
    private AccessibilityNodeInfo walk(AccessibilityNodeInfo n,Match m) {
        if(n==null)return null;if(m.accepts(n))return n;
        for(int i=0;i<n.getChildCount();i++){AccessibilityNodeInfo found=walk(n.getChild(i),m);if(found!=null)return found;}return null;
    }
    private AccessibilityNodeInfo find(Match m) {
        if(Build.VERSION.SDK_INT>=33) ui.clearCache();
        AccessibilityNodeInfo found=walk(ui.getRootInActiveWindow(),m);if(found!=null)return found;
        for(AccessibilityWindowInfo w:ui.getWindows()){AccessibilityNodeInfo root=w.getRoot();if(root!=null && context.getPackageName().contentEquals(root.getPackageName()==null?"":root.getPackageName())){found=walk(root,m);if(found!=null)return found;}}return null;
    }
    private AccessibilityNodeInfo await(Match m,long timeout) {
        long end=SystemClock.uptimeMillis()+timeout;AccessibilityNodeInfo n;
        do {n=find(m);if(n!=null)return n;SystemClock.sleep(150);}while(SystemClock.uptimeMillis()<end);
        try {
            if(Build.HARDWARE.equals("ranchu") || Build.HARDWARE.equals("goldfish")) {
                java.io.File file=new java.io.File(context.getExternalFilesDir(null),"framework-failure-"+phase.replaceAll("[^a-zA-Z0-9]","_")+".png");
                try(java.io.FileOutputStream stream=new java.io.FileOutputStream(file)) { ui.takeScreenshot().compress(android.graphics.Bitmap.CompressFormat.PNG,100,stream); }
            }
        } catch(Exception ignored) {}
        throw new AssertionError("Expected UI control missing in "+phase+" (sensitive values omitted)");
    }
    private Match text(String s){return n->s.contentEquals(n.getText()==null?"":n.getText());}
    private void click(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo action=n;
        for(int i=0;i<6 && action!=null && !action.isClickable();i++)action=action.getParent();
        if(action!=null && action.isClickable() && action.performAction(AccessibilityNodeInfo.ACTION_CLICK)){SystemClock.sleep(600);return;}
        Rect r=new Rect();n.getBoundsInScreen(r);assertFalse("Control must have visible bounds",r.isEmpty());
        long t=SystemClock.uptimeMillis();MotionEvent down=MotionEvent.obtain(t,t,MotionEvent.ACTION_DOWN,r.centerX(),r.centerY(),0);down.setSource(InputDevice.SOURCE_TOUCHSCREEN);assertTrue(ui.injectInputEvent(down,true));down.recycle();
        SystemClock.sleep(100);MotionEvent up=MotionEvent.obtain(t,SystemClock.uptimeMillis(),MotionEvent.ACTION_UP,r.centerX(),r.centerY(),0);up.setSource(InputDevice.SOURCE_TOUCHSCREEN);assertTrue(ui.injectInputEvent(up,true));up.recycle();SystemClock.sleep(600);
    }
    private void click(String s){try{ui.waitForIdle(300,3000);}catch(java.util.concurrent.TimeoutException ignored){}AccessibilityNodeInfo n;try{n=await(text(s),20000);}catch(AssertionError e){throw new AssertionError("Missing control: "+s+"; phase="+phase+"; reveal="+(find(text("Rivela numero"))!=null)+"; close="+(find(text("Close"))!=null)+"; recover="+(find(text("Recupera numero"))!=null));}click(n);}
    private void fill(String label,String value) {
        AccessibilityNodeInfo n=null;
        for(int i=0;i<16;i++) {
            n=find(text(label));if(n!=null)break;
            AccessibilityNodeInfo scroll=find(x->x.isScrollable() && x.isVisibleToUser());
            if(scroll==null){SystemClock.sleep(300);continue;}
            scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);SystemClock.sleep(350);
        }
        if(n==null)n=await(text(label),10000);
        for(int i=0;i<8 && n!=null && !n.isEditable();i++)n=n.getParent();
        assertNotNull("Editable field required",n);assertTrue(n.isEditable());
        Bundle b=new Bundle();b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value);
        assertTrue("Text input must succeed",n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,b));SystemClock.sleep(400);
    }
    private void back(){ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);SystemClock.sleep(500);}
    private void home(){
        context.startActivity(context.getPackageManager().getLaunchIntentForPackage(context.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        phase="home";
        long end=SystemClock.uptimeMillis()+25000;
        while(SystemClock.uptimeMillis()<end){
            if(find(n->n.getText()!=null && n.getText().toString().contains("App updated to v"))!=null){click("OK");SystemClock.sleep(500);}
            AccessibilityNodeInfo soldi=find(text("Finance"));if(soldi!=null){click(soldi);await(text("Transazioni"),20000);return;}
            SystemClock.sleep(200);
        }
        throw new AssertionError("Home Soldi navigation unavailable");
    }
    /** Rapid input through Android's normal focused-window dispatch, including delete. */
    @Test public void wordPulseRapidInsertionAndDeleteKeepEveryEdit() {
        assertTrue(Build.MODEL.toLowerCase(java.util.Locale.ROOT).contains("sdk"));
        assertTrue(Build.HARDWARE.equals("ranchu") || Build.HARDWARE.equals("goldfish"));
        context.startActivity(new Intent().setClassName(context.getPackageName(),
            "com.gernalix.personalhub.shortcut.WordPulseShortcutActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        phase="WordPulse rapid input";
        AccessibilityNodeInfo field=await(n->n.isEditable() && n.isVisibleToUser(),25000);
        click(field);
        click(await(n->"Clear current input".contentEquals(n.getContentDescription()==null?"":n.getContentDescription()),10000));
        await(n->n.isEditable() && (n.isShowingHintText() || n.getText()==null || n.getText().length()==0),10000);
        String input="abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyz";
        for(char letter:input.toCharArray()) {
            ins.sendKeyDownUpSync(KeyEvent.KEYCODE_A+letter-'a');
        }
        await(text(input),10000);
        for(int i=0;i<26;i++) ins.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL);
        await(text(input.substring(0,26)),10000);
        for(char letter:"fasttyping".toCharArray()) ins.sendKeyDownUpSync(KeyEvent.KEYCODE_A+letter-'a');
        await(text(input.substring(0,26)+"fasttyping"),10000);
        for(int i=0;i<36;i++) ins.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL);
        await(n->n.isEditable() && (n.isShowingHintText() || n.getText()==null || n.getText().length()==0),10000);
        long previous;
        try(SQLiteDatabase db=database();Cursor c=db.rawQuery("SELECT coalesce(max(id),0) FROM word_entries",null)) { c.moveToFirst();previous=c.getLong(0); }
        String finalWord="typingproofqa";
        for(char letter:finalWord.toCharArray()) ins.sendKeyDownUpSync(KeyEvent.KEYCODE_A+letter-'a');
        await(text(finalWord),10000);ins.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER);
        boolean saved=false;long deadline=SystemClock.uptimeMillis()+15000;
        do {
            try(SQLiteDatabase db=database();Cursor c=db.rawQuery("SELECT inserted_character_count,deleted_character_count,final_character_count FROM word_entries WHERE id>? AND original_word=? ORDER BY id DESC LIMIT 1",new String[]{Long.toString(previous),finalWord})) {
                if(c.moveToFirst()) {
                    assertEquals(input.length()+10+finalWord.length(),c.getInt(0));
                    assertEquals(input.length()+10,c.getInt(1));assertEquals(finalWord.length(),c.getInt(2));saved=true;break;
                }
            }
            SystemClock.sleep(150);
        } while(SystemClock.uptimeMillis()<deadline);
        assertTrue("Submitted word and exact insertion/deletion metrics must persist",saved);
    }
    private SQLiteDatabase database(){return SQLiteDatabase.openDatabase(context.getDatabasePath("personalhub.db").getPath(),null,SQLiteDatabase.OPEN_READWRITE);}
    private void fk(SQLiteDatabase db){try(Cursor c=db.rawQuery("PRAGMA foreign_key_check",null)){assertFalse(c.moveToFirst());}}
    @Test public void frozenArtifactPersistsLinesAndPlainCards() throws Exception {
        assertTrue("Emulator required",Build.MODEL.toLowerCase().contains("sdk") && (Build.HARDWARE.equals("ranchu")||Build.HARDWARE.equals("goldfish")));
        assertTrue(context.getPackageName().matches("com\\.gernalix\\.personalhub(?:\\.qa[0-9]*)?"));
        AccessibilityServiceInfo info=ui.getServiceInfo();info.flags|=AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;ui.setServiceInfo(info);
        String marker="Final framework QA "+UUID.randomUUID().toString().substring(0,8), account=UUID.randomUUID().toString(),tx=UUID.randomUUID().toString();
        home();ins.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME);
        try(SQLiteDatabase db=database()){
            assertEquals(com.gernalix.personalhub.core.database.PersonalHubDatabase.SCHEMA_VERSION,db.getVersion());
            db.execSQL("DELETE FROM finance_cards WHERE name LIKE 'Final framework QA %' OR name LIKE 'Final artifact QA %' OR name LIKE 'Soldi QA %'");
            try(Cursor c=db.rawQuery("SELECT count(*) FROM finance_cards",null)){c.moveToFirst();assertEquals("Disposable card fixture required",0,c.getInt(0));}
            long now=System.currentTimeMillis();
            db.beginTransaction();try{
                db.execSQL("INSERT INTO finance_accounts(id,name,currency,openingBalance,openedAt,included) VALUES(?,?,'DKK','100',0,1)",new Object[]{account,marker});
                db.execSQL("INSERT INTO finance_titles(name,canonical_id) VALUES(?,'')",new Object[]{marker});
                long title;try(Cursor c=db.rawQuery("SELECT id FROM finance_titles WHERE name=?",new String[]{marker})){c.moveToFirst();title=c.getLong(0);}
                db.execSQL("INSERT INTO finance_transactions(accountId,uuid,titleId,amount,currency,fromReceipt,notes,occurredAt,createdAt,updatedAt) VALUES(?,?,?,'-12.5','DKK',1,'',?,?,?)",new Object[]{account,tx,title,now,now,now});
                long id;try(Cursor c=db.rawQuery("SELECT id FROM finance_transactions WHERE uuid=?",new String[]{tx})){c.moveToFirst();id=c.getLong(0);}
                db.execSQL("INSERT INTO finance_line_items(transactionId,name,quantity,unitPrice,uuid) VALUES(?,'Framework QA milk','2','3',?)",new Object[]{id,UUID.randomUUID().toString()});
                db.execSQL("INSERT INTO finance_line_items(transactionId,name,quantity,unitPrice,uuid) VALUES(?,'Framework QA bread','1','4',?)",new Object[]{id,UUID.randomUUID().toString()});db.setTransactionSuccessful();
            }finally{db.endTransaction();}
        }
        home();phase="transaction";
        AccessibilityNodeInfo row=await(text(marker),20000), expand=null;
        for(int i=0;i<6 && row!=null && expand==null;i++,row=row.getParent()) {
            expand=walk(row,n->"Show products".contentEquals(n.getContentDescription()==null?"":n.getContentDescription()));
        }
        assertNotNull("Expand the transaction created by this test",expand);click(expand);
        await(n->n.getText()!=null && n.getText().toString().contains("Framework QA milk"),10000);
        await(text("2"),10000);
        await(n->n.getText()!=null && n.getText().toString().contains("×"),10000);
        click(marker);await(text("Edit transaction"),10000);back();home();click("Cards");click("Add card");phase="card-editor";
        fill("Card name",marker);fill("Expiry (MM/YYYY)","12/2030");
        StringBuilder digits=new StringBuilder();for(int i=0;i<16;i++)digits.append((char)('0'+(i+3)%10));String number=digits.toString();
        fill("Full number",number);click("Save");await(text(number),20000);
        assertNotNull("Complete card number visible",find(text(number)));
        try(SQLiteDatabase db=database()){
            try(Cursor c=db.rawQuery("SELECT number,lastFour FROM finance_cards WHERE name=?",new String[]{marker})){assertTrue(c.moveToFirst());assertEquals(number,c.getString(0));assertEquals(number.substring(12),c.getString(1));}
            File copy=new File(context.getCacheDir(),"framework-export-"+UUID.randomUUID()+".db");db.execSQL("VACUUM INTO ?",new Object[]{copy.getPath()});
            try(SQLiteDatabase check=SQLiteDatabase.openDatabase(copy.getPath(),null,SQLiteDatabase.OPEN_READWRITE)){
                try(Cursor c=check.rawQuery("PRAGMA integrity_check",null)){assertTrue(c.moveToFirst());assertEquals("ok",c.getString(0));}fk(check);
                try(Cursor c=check.rawQuery("SELECT number FROM finance_cards WHERE name=?",new String[]{marker})){assertTrue(c.moveToFirst());assertEquals(number,c.getString(0));}
            }
            assertTrue(new String(Files.readAllBytes(copy.toPath()),StandardCharsets.ISO_8859_1).contains(number));assertTrue(copy.delete());fk(db);
        }
        phase="card-edit";click("Edit");
        String updatedNumber=number.substring(0,15)+"9";
        fill("Full number",updatedNumber);click("Save");await(text(updatedNumber),10000);
        try(SQLiteDatabase db=database()){
            try(Cursor c=db.rawQuery("SELECT number FROM finance_cards WHERE name=?",new String[]{marker})){
                assertTrue(c.moveToFirst());assertEquals(updatedNumber,c.getString(0));
            }
        }
        try(SQLiteDatabase db=database()){
            db.beginTransaction();try{
                db.execSQL("DELETE FROM finance_cards WHERE name=?",new Object[]{marker});
                db.execSQL("DELETE FROM finance_line_items WHERE transactionId IN (SELECT id FROM finance_transactions WHERE uuid=?)",new Object[]{tx});db.execSQL("DELETE FROM finance_transactions WHERE uuid=?",new Object[]{tx});
                db.execSQL("DELETE FROM finance_accounts WHERE id=?",new Object[]{account});db.execSQL("DELETE FROM finance_titles WHERE name=? AND NOT EXISTS (SELECT 1 FROM finance_transactions WHERE titleId=finance_titles.id)",new Object[]{marker});db.setTransactionSuccessful();
            }finally{db.endTransaction();}fk(db);
        }ins.sendKeyDownUpSync(KeyEvent.KEYCODE_HOME);
    }
    /** Read-only, physical-only acceptance; intentionally cannot run on an emulator. */
    public static class PixelReadback {
        @Test public void oneAcknowledgedUpdateAndCurrentSchema() throws Exception {
            org.junit.Assume.assumeTrue("Requires the explicit framework runner",FinalArtifactInstrumentation.active!=null);
            Context c=FinalArtifactInstrumentation.active.getTargetContext();assertEquals("com.gernalix.personalhub",c.getPackageName());assertTrue(Build.MODEL.replace(' ','_').equalsIgnoreCase("Pixel_8a"));assertFalse(Build.HARDWARE.equals("ranchu")||Build.HARDWARE.equals("goldfish")||Build.MODEL.toLowerCase().contains("sdk"));
            long version=c.getPackageManager().getPackageInfo(c.getPackageName(),0).getLongVersionCode();android.content.SharedPreferences p=c.getSharedPreferences("app-update-acknowledgement",0);assertEquals(version,p.getLong("observed-version",0));assertEquals(version,p.getLong("acknowledged-version",0));
            String schemaDirectory = "com.gernalix.personalhub.core.database.PersonalHubDatabase";
            Class<?> environment = Class.forName("ai.onnxruntime.OrtEnvironment", true, c.getClassLoader());
            assertNotNull(environment.getMethod("getEnvironment").invoke(null));
            int versionOfSchema = 0;
            for (String file : c.getAssets().list(schemaDirectory)) {
                if (file.matches("[0-9]+\\.json")) {
                    versionOfSchema = Math.max(versionOfSchema, Integer.parseInt(file.split("\\.")[0]));
                }
            }
            assertTrue(versionOfSchema > 0);
            String expected;try(java.io.InputStream in=c.getAssets().open(schemaDirectory + "/" + versionOfSchema + ".json")){expected=new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getJSONObject("database").getString("identityHash");}
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(c.getDatabasePath("personalhub.db").getPath(),null,SQLiteDatabase.OPEN_READONLY)){
                assertEquals(versionOfSchema,db.getVersion());try(Cursor cur=db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id=42",null)){assertTrue(cur.moveToFirst());assertEquals(expected,cur.getString(0));}
                try(Cursor cur=db.rawQuery("SELECT count(*) FROM mutation_events WHERE event_type='app.version.updated' AND entity_id=?",new String[]{Long.toString(version)})){cur.moveToFirst();assertEquals(1,cur.getInt(0));}
                try(Cursor cur=db.rawQuery("SELECT module,entity_type,actor_type,actor_source,after_json FROM mutation_events WHERE event_type='app.version.updated' AND entity_id=?",new String[]{Long.toString(version)})){assertTrue(cur.moveToFirst());assertEquals("settings",cur.getString(0));assertEquals("app_version",cur.getString(1));assertEquals("system",cur.getString(2));assertEquals("package-update",cur.getString(3));assertEquals(version,new JSONObject(cur.getString(4)).getLong("version"));}
                try (Cursor integrity = db.rawQuery("PRAGMA integrity_check", null)) {
                    assertTrue(integrity.moveToFirst());
                    assertEquals("ok", integrity.getString(0));
                    assertFalse(integrity.moveToNext());
                }
                try(Cursor cur=db.rawQuery("PRAGMA foreign_key_check",null)){assertFalse(cur.moveToFirst());}
            }
        }
        /** Optional readback of real archived data and its existing SAF export; no bank calls. */
        @Test public void completeBankArchiveIsPlainAndPresentInAutoExport() throws Exception {
            org.junit.Assume.assumeTrue(FinalArtifactInstrumentation.active!=null);
            FinalArtifactInstrumentation runner=FinalArtifactInstrumentation.active;
            String requested=runner.arguments.getString("minimumRawRecords");
            org.junit.Assume.assumeTrue("Bank archive acquisition must precede this readback",requested!=null);
            Context c=runner.getTargetContext();
            assertEquals("com.gernalix.personalhub",c.getPackageName());
            assertTrue(Build.MODEL.replace(' ','_').equalsIgnoreCase("Pixel_8a"));
            assertFalse(Build.HARDWARE.equals("ranchu")||Build.HARDWARE.equals("goldfish"));
            long minimum=Long.parseLong(requested);assertTrue(minimum>0);
            try {
                try(SQLiteDatabase db=SQLiteDatabase.openDatabase(c.getDatabasePath("personalhub.db").getPath(),null,SQLiteDatabase.OPEN_READONLY)) {
                    verifyBankRecords(db,minimum);
                }
                File detached=new File(c.getCacheDir(),"banking-autoexport-readback.db");
                boolean verified=false;long deadline=SystemClock.uptimeMillis()+45000;
                try {
                    do {
                        String document=c.getSharedPreferences("personalhub_transfer",0).getString("canonical_document_uri",null);
                        if(document!=null) {
                            try(java.io.InputStream input=c.getContentResolver().openInputStream(android.net.Uri.parse(document));java.io.FileOutputStream output=new java.io.FileOutputStream(detached)) {
                                assertNotNull(input);input.transferTo(output);
                            }
                            try(SQLiteDatabase copy=SQLiteDatabase.openDatabase(detached.getPath(),null,SQLiteDatabase.OPEN_READWRITE)) {
                                try(Cursor rows=copy.rawQuery("SELECT count(*) FROM hub_preferences WHERE namespace LIKE 'soldi.banking.raw.v1.%'",null)) {
                                    rows.moveToFirst();
                                    if(rows.getLong(0)>=minimum) {
                                        verifyBankRecords(copy,minimum);
                                        try(Cursor check=copy.rawQuery("PRAGMA integrity_check",null)){assertTrue(check.moveToFirst());assertTrue("Export integrity", "ok".equals(check.getString(0)));}
                                        verified=true;
                                    }
                                }
                            }
                        }
                        if(!verified)SystemClock.sleep(1000);
                    } while(!verified && SystemClock.uptimeMillis()<deadline);
                    assertTrue("Complete raw bank responses must reach the configured SQLite auto-export",verified);
                } finally { if(detached.exists())assertTrue(detached.delete()); }
            } catch(Exception error) {
                throw new AssertionError("Private bank archive readback failed: "+error.getClass().getSimpleName());
            }
        }
        private void verifyBankRecords(SQLiteDatabase db,long minimum) throws Exception {
            long count=0;
            try(Cursor rows=db.rawQuery("SELECT json FROM hub_preferences WHERE namespace LIKE 'soldi.banking.raw.v1.%'",null)) {
                while(rows.moveToNext()) {
                    JSONObject record=new JSONObject(rows.getString(0));
                    byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(record.getString("payload_json").getBytes(StandardCharsets.UTF_8));
                    StringBuilder hex=new StringBuilder();for(byte value:digest)hex.append(String.format(java.util.Locale.ROOT,"%02x",value&255));
                    assertTrue("Stored bank payload SHA must match",hex.toString().equals(record.getString("sha256")));
                    count++;
                }
            }
            assertTrue("All backend archive records must be retained",count>=minimum);
            try(Cursor state=db.rawQuery("SELECT json FROM hub_preferences WHERE namespace='soldi.banking.raw.cursor.v1'",null)) {
                assertTrue("Archive cursor required",state.moveToFirst());
                assertTrue("Archive cursor must advance",new JSONObject(state.getString(0)).getLong("seq")>0);
            }
        }

    }
}
