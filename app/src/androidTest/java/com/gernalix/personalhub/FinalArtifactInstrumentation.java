package com.gernalix.personalhub;

import android.app.Instrumentation;
import android.os.Bundle;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;
import org.junit.runner.Description;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;

/** Framework/JUnit-only runner: no shared AndroidX or Kotlin runtime dependency on the R8 target. */
public final class FinalArtifactInstrumentation extends Instrumentation {
    static FinalArtifactInstrumentation active;
    Bundle arguments;
    @Override public void onCreate(Bundle args) { super.onCreate(args); active=this; arguments=args; start(); }
    @Override public void onStart() {
        final boolean pixel="pixel".equals(arguments.getString("mode"));
        JUnitCore core=new JUnitCore();
        core.addListener(new RunListener() {
            boolean failed;
            private Bundle status(Description d) {
                Bundle b=new Bundle(); b.putString("id","FrameworkJUnitRunner"); b.putInt("numtests",1); b.putInt("current",1);
                b.putString("class",d.getClassName());b.putString("test",d.getMethodName());return b;
            }
            @Override public void testStarted(Description d) { failed=false;sendStatus(1,status(d)); }
            @Override public void testFailure(Failure f) { failed=true;Bundle b=status(f.getDescription());b.putString("stack",f.getTrace());sendStatus(-2,b); }
            @Override public void testFinished(Description d) { if(!failed) sendStatus(0,status(d)); }
        });
        Result r=core.run(pixel ? FinalArtifactFrameworkTest.PixelReadback.class : FinalArtifactFrameworkTest.class);
        Bundle result=new Bundle();result.putString("stream","\nTime: "+r.getRunTime()/1000.0+"\n"+(r.wasSuccessful()?"OK ("+r.getRunCount()+" test)":"FAILURES!!! Tests run: "+r.getRunCount()+", Failures: "+r.getFailureCount())+"\n");
        finish(r.wasSuccessful()?-1:0,result);
    }
}
