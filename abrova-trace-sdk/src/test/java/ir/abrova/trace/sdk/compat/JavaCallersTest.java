package ir.abrova.trace.sdk.compat;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import ir.abrova.trace.sdk.AbrovaTrace;
import ir.abrova.trace.sdk.models.MessageLevel;
import kotlin.Unit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Java code written for earlier versions still compiles, and the new level form is callable from Java. */
public class JavaCallersTest {

    @Test
    public void earlierCallsAndLevelCallCompile() {
        Exception e = new IllegalStateException("x");
        AtomicInteger calls = new AtomicInteger();

        // Earlier forms (the SDK is not started here: nothing is sent)
        AbrovaTrace.captureException(e);
        AbrovaTrace.captureException(e, null);
        AbrovaTrace.captureException(e, "m");
        AbrovaTrace.captureException(e, "m", Collections.<String, Object>emptyMap());
        AbrovaTrace.captureException(e, "m", Collections.<String, Object>emptyMap(), Collections.<String, String>emptyMap());
        AbrovaTrace.captureException(e, null, Collections.<String, Object>emptyMap(), Collections.<String, String>emptyMap(),
                (ok, msg) -> { calls.incrementAndGet(); return Unit.INSTANCE; });
        AbrovaTrace.captureMessage("m");
        AbrovaTrace.captureMessage("m", MessageLevel.WARNING);

        // New: level
        AbrovaTrace.captureException(e, null, Collections.<String, Object>emptyMap(), Collections.<String, String>emptyMap(),
                MessageLevel.WARNING, (ok, msg) -> { calls.incrementAndGet(); return Unit.INSTANCE; });
        AbrovaTrace.captureException(e, null, Collections.<String, Object>emptyMap(), Collections.<String, String>emptyMap(),
                MessageLevel.WARNING, null);

        assertEquals(2, calls.get());
    }
}
