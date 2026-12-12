package xyz.zhuzeitou.qrcode;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class QrcodeLogTest {

    private static final class ConfigureCall {
        final boolean enabled;
        final int minLevel;

        ConfigureCall(boolean enabled, int minLevel) {
            this.enabled = enabled;
            this.minLevel = minLevel;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ConfigureCall)) return false;
            ConfigureCall that = (ConfigureCall) other;
            return enabled == that.enabled && minLevel == that.minLevel;
        }

        @Override
        public int hashCode() {
            return Objects.hash(enabled, minLevel);
        }

        @Override
        public String toString() {
            return "ConfigureCall{enabled=" + enabled + ", minLevel=" + minLevel + "}";
        }
    }

    private static final class FakeSinkBackend implements SinkBackend {
        final List<ConfigureCall> calls = new ArrayList<>();
        int nextError = 0;
        Runnable onConfigure;

        @Override
        public int configure(boolean enabled, int minLevel) {
            calls.add(new ConfigureCall(enabled, minLevel));
            if (onConfigure != null) {
                onConfigure.run();
            }
            return nextError;
        }
    }

    private static final class ManualDispatcher implements MainThreadDispatcher {
        boolean mainThread;
        boolean acceptPosts = true;
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override
        public boolean isMainThread() {
            return mainThread;
        }

        @Override
        public boolean post(Runnable task) {
            if (!acceptPosts) {
                return false;
            }
            queue.addLast(task);
            return true;
        }

        int pendingCount() {
            return queue.size();
        }

        int drainCurrentBatch() {
            int count = queue.size();
            for (int i = 0; i < count; i++) {
                Runnable task = queue.pollFirst();
                if (task != null) {
                    task.run();
                }
            }
            return count;
        }

        int drainAll() {
            int ran = 0;
            while (!queue.isEmpty()) {
                if (ran >= 1000) {
                    throw new AssertionError("Exceeded manual dispatch drain limit");
                }
                Runnable task = queue.pollFirst();
                if (task != null) {
                    task.run();
                    ran++;
                }
            }
            return ran;
        }
    }

    private static final class NamedCallback implements QrcodeLogCallback {
        final String name;
        final List<QrcodeLogEvent> events = new ArrayList<>();

        NamedCallback(String name) {
            this.name = name;
        }

        @Override
        public void onLog(QrcodeLogEvent event) {
            events.add(event);
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof NamedCallback)) return false;
            return Objects.equals(name, ((NamedCallback) other).name);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(name);
        }
    }

    private static QrcodeLogEvent event(LogLevel level, String message) {
        return new QrcodeLogEvent(
                level,
                QrcodeResults.QrcodeErrorCode.OK,
                "testOp",
                message,
                11L,
                22L
        );
    }

    @Test
    public void lazyEnableDisableAndDuplicateSuppression() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        assertTrue(backend.calls.isEmpty());

        sink.add(null);
        sink.addMainThread(null);
        sink.remove(null);
        sink.removeMainThread(null);
        sink.clear();
        sink.clearMainThread();
        assertTrue(backend.calls.isEmpty());

        NamedCallback directA = new NamedCallback("a");
        NamedCallback directADup = new NamedCallback("a");
        NamedCallback mainB = new NamedCallback("b");

        sink.add(directA);
        assertEquals(Collections.singletonList(new ConfigureCall(true, LogLevel.WARN.nativeValue())), backend.calls);

        sink.add(directADup);
        assertEquals(1, backend.calls.size());

        sink.addMainThread(mainB);
        assertEquals(1, backend.calls.size());

        QrcodeLogEvent warnEvent = event(LogLevel.WARN, "hello");
        sink.dispatch(warnEvent);
        assertEquals(1, directA.events.size());
        assertEquals(0, directADup.events.size());

        sink.remove(new NamedCallback("a"));
        assertEquals(1, backend.calls.size());

        sink.removeMainThread(mainB);
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.WARN.nativeValue()),
                new ConfigureCall(false, LogLevel.WARN.nativeValue())
        ), backend.calls);

        dispatcher.drainAll();
        assertTrue(mainB.events.isEmpty());

        sink.add(directA);
        sink.addMainThread(mainB);
        sink.clear();
        assertEquals(3, backend.calls.size());
        sink.clearMainThread();
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.WARN.nativeValue()),
                new ConfigureCall(false, LogLevel.WARN.nativeValue()),
                new ConfigureCall(true, LogLevel.WARN.nativeValue()),
                new ConfigureCall(false, LogLevel.WARN.nativeValue())
        ), backend.calls);
    }

    @Test
    public void setMinimumLevelBeforeAndAfterListeners() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG));
        assertTrue(backend.calls.isEmpty());

        NamedCallback cb = new NamedCallback("cb");
        sink.add(cb);
        assertEquals(Collections.singletonList(new ConfigureCall(true, LogLevel.DEBUG.nativeValue())), backend.calls);

        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO));
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO));
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.DEBUG.nativeValue()),
                new ConfigureCall(true, LogLevel.INFO.nativeValue())
        ), backend.calls);

        sink.remove(cb);
        assertEquals(0, sink.setMinimumLevel(LogLevel.VERBOSE));
        assertEquals(3, backend.calls.size());

        sink.addMainThread(cb);
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.DEBUG.nativeValue()),
                new ConfigureCall(true, LogLevel.INFO.nativeValue()),
                new ConfigureCall(false, LogLevel.INFO.nativeValue()),
                new ConfigureCall(true, LogLevel.VERBOSE.nativeValue())
        ), backend.calls);
    }

    @Test
    public void backendFailureRecoversOnSubsequentReconcile() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);
        NamedCallback cb = new NamedCallback("cb");

        backend.nextError = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue();
        sink.add(cb);
        assertEquals(Collections.singletonList(new ConfigureCall(true, LogLevel.WARN.nativeValue())), backend.calls);

        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue(), sink.setMinimumLevel(LogLevel.DEBUG));
        assertEquals(2, backend.calls.size());

        backend.nextError = 0;
        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG));
        assertEquals(3, backend.calls.size());
        assertEquals(new ConfigureCall(true, LogLevel.DEBUG.nativeValue()), backend.calls.get(2));

        QrcodeLogEvent debugEvent = event(LogLevel.DEBUG, "ok");
        sink.dispatch(debugEvent);
        assertEquals(Collections.singletonList(debugEvent), cb.events);

        backend.nextError = QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
        sink.remove(cb);
        assertEquals(new ConfigureCall(false, LogLevel.DEBUG.nativeValue()), backend.calls.get(3));

        backend.nextError = 0;
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO));
        assertEquals(new ConfigureCall(false, LogLevel.INFO.nativeValue()), backend.calls.get(4));
    }

    @Test
    public void dispatchAppliesLevelFilterAndMapsNativeEvents() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        dispatcher.mainThread = true;
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        List<QrcodeLogEvent> directEvents = new ArrayList<>();
        List<QrcodeLogEvent> mainEvents = new ArrayList<>();
        sink.add(directEvents::add);
        sink.addMainThread(mainEvents::add);
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO));

        sink.dispatch(event(LogLevel.VERBOSE, "v"));
        sink.dispatch(event(LogLevel.DEBUG, "d"));
        sink.dispatchFromNative(-1, 0, 1L, 2L, "bad", "ignored");
        sink.dispatchFromNative(99, 0, 1L, 2L, "bad", "ignored");
        sink.dispatchFromNative(LogLevel.DEBUG.nativeValue(), 0, 1L, 2L, "filtered", "ignored");
        assertTrue(directEvents.isEmpty());
        assertTrue(mainEvents.isEmpty());

        QrcodeLogEvent infoEvent = event(LogLevel.INFO, "info");
        sink.dispatch(infoEvent);
        sink.dispatchFromNative(
                LogLevel.ERROR.nativeValue(),
                -999,
                0x8000000000000001L,
                -1L,
                null,
                null
        );

        assertEquals(2, directEvents.size());
        assertEquals(directEvents, mainEvents);
        assertEquals(infoEvent, directEvents.get(0));

        QrcodeLogEvent nativeMapped = directEvents.get(1);
        assertEquals(LogLevel.ERROR, nativeMapped.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, nativeMapped.getErrorCode());
        assertEquals("", nativeMapped.getOperation());
        assertEquals("", nativeMapped.getMessage());
        assertEquals(0x8000000000000001L, nativeMapped.getDetectorId());
        assertEquals(-1L, nativeMapped.getResultId());
    }

    @Test
    public void listenerExceptionIsolationAcrossDirectAndMainThread() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        List<QrcodeLogEvent> directGood = new ArrayList<>();
        List<QrcodeLogEvent> mainGood = new ArrayList<>();

        sink.add(e -> {
            throw new IllegalStateException("direct boom");
        });
        sink.add(e -> {
            throw new AssertionError("direct error");
        });
        sink.add(directGood::add);

        sink.addMainThread(e -> {
            throw new RuntimeException("main boom");
        });
        sink.addMainThread(mainGood::add);

        QrcodeLogEvent warnEvent = event(LogLevel.WARN, "survive");
        sink.dispatch(warnEvent);
        assertEquals(Collections.singletonList(warnEvent), directGood);
        assertTrue(mainGood.isEmpty());

        dispatcher.drainAll();
        assertEquals(Collections.singletonList(warnEvent), mainGood);
    }

    @Test
    public void queuedMainThreadCancellationForRemoveRemoveReaddPartialAndClear() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        List<QrcodeLogEvent> eventsA = new ArrayList<>();
        List<QrcodeLogEvent> eventsB = new ArrayList<>();
        List<QrcodeLogEvent> eventsC = new ArrayList<>();
        QrcodeLogCallback cbA = eventsA::add;
        QrcodeLogCallback cbB = eventsB::add;
        QrcodeLogCallback cbC = eventsC::add;

        sink.addMainThread(cbA);
        sink.addMainThread(cbB);
        sink.addMainThread(cbC);

        QrcodeLogEvent e1 = event(LogLevel.WARN, "e1");
        sink.dispatch(e1);
        assertEquals(1, dispatcher.pendingCount());

        sink.removeMainThread(cbA);
        sink.removeMainThread(cbB);
        sink.addMainThread(cbB);

        QrcodeLogEvent e2 = event(LogLevel.ERROR, "e2");
        sink.dispatch(e2);
        assertEquals(2, dispatcher.pendingCount());

        dispatcher.drainAll();
        assertTrue(eventsA.isEmpty());
        assertEquals(Collections.singletonList(e2), eventsB);
        assertEquals(Arrays.asList(e1, e2), eventsC);

        QrcodeLogEvent e3 = event(LogLevel.ERROR, "e3");
        sink.dispatch(e3);
        assertEquals(1, dispatcher.pendingCount());
        sink.clearMainThread();
        dispatcher.drainAll();

        assertTrue(eventsA.isEmpty());
        assertEquals(Collections.singletonList(e2), eventsB);
        assertEquals(Arrays.asList(e1, e2), eventsC);
    }

    @Test
    public void snapshotCapturedBeforeAnyCallbackRuns() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        List<QrcodeLogEvent> lateDirectEvents = new ArrayList<>();
        List<QrcodeLogEvent> lateMainEvents = new ArrayList<>();
        List<QrcodeLogEvent> removedMainEvents = new ArrayList<>();
        QrcodeLogCallback lateDirect = lateDirectEvents::add;
        QrcodeLogCallback lateMain = lateMainEvents::add;
        QrcodeLogCallback removedMain = removedMainEvents::add;

        sink.add(e -> {
            sink.add(lateDirect);
            sink.addMainThread(lateMain);
            sink.removeMainThread(removedMain);
        });
        sink.addMainThread(removedMain);

        QrcodeLogEvent e1 = event(LogLevel.WARN, "e1");
        sink.dispatch(e1);
        dispatcher.drainAll();

        assertTrue(lateDirectEvents.isEmpty());
        assertTrue(lateMainEvents.isEmpty());
        assertTrue(removedMainEvents.isEmpty());

        QrcodeLogEvent e2 = event(LogLevel.ERROR, "e2");
        sink.dispatch(e2);
        dispatcher.drainAll();

        assertEquals(Collections.singletonList(e2), lateDirectEvents);
        assertEquals(Collections.singletonList(e2), lateMainEvents);
        assertTrue(removedMainEvents.isEmpty());
    }

    @Test
    public void reentrantMutationInsideDirectAndQueuedCallbacksDefersReconcile() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        AtomicInteger callsAtDirectEntry = new AtomicInteger(-1);
        AtomicInteger callsAtDirectExit = new AtomicInteger(-1);
        List<QrcodeLogCallback> directRef = new ArrayList<>(1);
        QrcodeLogCallback directCb = e -> {
            callsAtDirectEntry.set(backend.calls.size());
            sink.remove(directRef.get(0));
            sink.setMinimumLevel(LogLevel.DEBUG);
            callsAtDirectExit.set(backend.calls.size());
        };
        directRef.add(directCb);

        sink.add(directCb);
        assertEquals(1, backend.calls.size());

        sink.dispatch(event(LogLevel.WARN, "direct-trigger"));
        assertEquals(1, callsAtDirectEntry.get());
        assertEquals(1, callsAtDirectExit.get());
        assertEquals(1, backend.calls.size());
        assertEquals(1, dispatcher.pendingCount());

        dispatcher.drainAll();
        assertEquals(2, backend.calls.size());
        assertEquals(new ConfigureCall(false, LogLevel.DEBUG.nativeValue()), backend.calls.get(1));

        AtomicInteger callsAtMainEntry = new AtomicInteger(-1);
        AtomicInteger callsAtMainExit = new AtomicInteger(-1);
        List<QrcodeLogCallback> mainRef = new ArrayList<>(1);
        QrcodeLogCallback mainCb = e -> {
            callsAtMainEntry.set(backend.calls.size());
            sink.removeMainThread(mainRef.get(0));
            sink.setMinimumLevel(LogLevel.ERROR);
            callsAtMainExit.set(backend.calls.size());
        };
        mainRef.add(mainCb);

        sink.addMainThread(mainCb);
        assertEquals(3, backend.calls.size());
        assertEquals(new ConfigureCall(true, LogLevel.DEBUG.nativeValue()), backend.calls.get(2));

        sink.dispatch(event(LogLevel.DEBUG, "main-trigger"));
        assertEquals(1, dispatcher.pendingCount());

        // Queued main-thread callback must also defer its reconcile rather than configuring synchronously.
        dispatcher.drainCurrentBatch();
        assertEquals(3, callsAtMainEntry.get());
        assertEquals(3, callsAtMainExit.get());
        assertEquals(3, backend.calls.size());
        assertEquals(1, dispatcher.pendingCount());

        dispatcher.drainAll();
        assertEquals(4, backend.calls.size());
        assertEquals(new ConfigureCall(false, LogLevel.ERROR.nativeValue()), backend.calls.get(3));
    }

    @Test
    public void nestedDispatchAcrossTwoSinksAndSelfRecursionSuppression() {
        FakeSinkBackend outerBackend = new FakeSinkBackend();
        FakeSinkBackend innerBackend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink outerSink = new ManagedLogSink(outerBackend, dispatcher);
        ManagedLogSink innerSink = new ManagedLogSink(innerBackend, dispatcher);

        List<QrcodeLogEvent> outerEvents = new ArrayList<>();
        List<QrcodeLogEvent> innerEvents = new ArrayList<>();
        AtomicInteger innerCallsBeforeOuterReturns = new AtomicInteger(-1);
        AtomicInteger queuedBeforeOuterReturns = new AtomicInteger(-1);

        QrcodeLogEvent selfRecurseEvent = event(LogLevel.ERROR, "self-recurse");
        QrcodeLogEvent nestedInnerEvent = event(LogLevel.WARN, "nested-inner");

        outerSink.add(e -> {
            outerEvents.add(e);
            outerSink.dispatch(selfRecurseEvent);
            innerSink.dispatch(nestedInnerEvent);
            innerCallsBeforeOuterReturns.set(innerBackend.calls.size());
            queuedBeforeOuterReturns.set(dispatcher.pendingCount());
        });
        innerSink.add(e -> {
            innerEvents.add(e);
            innerSink.setMinimumLevel(LogLevel.ERROR);
        });

        QrcodeLogEvent outerEvent = event(LogLevel.WARN, "outer");
        outerSink.dispatch(outerEvent);

        assertEquals(Collections.singletonList(outerEvent), outerEvents);
        assertEquals(Collections.singletonList(nestedInnerEvent), innerEvents);
        assertEquals(1, innerCallsBeforeOuterReturns.get());
        assertEquals(1, queuedBeforeOuterReturns.get());
        assertEquals(1, innerBackend.calls.size());

        dispatcher.drainAll();
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.WARN.nativeValue()),
                new ConfigureCall(true, LogLevel.ERROR.nativeValue())
        ), innerBackend.calls);
    }

    @Test
    public void queuedMainThreadDispatchGuardsSelfRecursionAndAllowsOtherSink() {
        FakeSinkBackend outerBackend = new FakeSinkBackend();
        FakeSinkBackend innerBackend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink outerSink = new ManagedLogSink(outerBackend, dispatcher);
        ManagedLogSink innerSink = new ManagedLogSink(innerBackend, dispatcher);

        List<QrcodeLogEvent> innerMainEvents = new ArrayList<>();
        List<QrcodeLogEvent> outerDirectEvents = new ArrayList<>();
        QrcodeLogEvent innerSelfEvent = event(LogLevel.ERROR, "inner-self");
        QrcodeLogEvent crossToOuterEvent = event(LogLevel.ERROR, "cross-outer");

        outerSink.add(outerDirectEvents::add);
        innerSink.addMainThread(e -> {
            innerMainEvents.add(e);
            innerSink.dispatch(innerSelfEvent);
            outerSink.dispatch(crossToOuterEvent);
        });

        QrcodeLogEvent initialEvent = event(LogLevel.WARN, "initial");
        innerSink.dispatch(initialEvent);
        assertTrue(innerMainEvents.isEmpty());
        assertEquals(1, dispatcher.pendingCount());

        dispatcher.drainCurrentBatch();
        assertEquals(Collections.singletonList(initialEvent), innerMainEvents);
        assertEquals(Collections.singletonList(crossToOuterEvent), outerDirectEvents);
        assertEquals(0, dispatcher.pendingCount());
    }

    @Test
    public void dispatchAndBackendConfigureDoNotHoldLockAcrossCallbacksOrBackend() throws Exception {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        AtomicBoolean backendLockFree = new AtomicBoolean(false);
        backend.onConfigure = () -> {
            CountDownLatch done = new CountDownLatch(1);
            Thread probe = new Thread(() -> {
                sink.dispatch(event(LogLevel.VERBOSE, "probe-during-configure"));
                done.countDown();
            });
            probe.start();
            try {
                backendLockFree.set(done.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        AtomicBoolean callbackLockFree = new AtomicBoolean(false);
        sink.add(e -> {
            CountDownLatch done = new CountDownLatch(1);
            Thread probe = new Thread(() -> {
                sink.dispatch(event(LogLevel.VERBOSE, "probe-during-callback"));
                done.countDown();
            });
            probe.start();
            try {
                callbackLockFree.set(done.await(2, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });

        assertTrue(backendLockFree.get());
        backend.onConfigure = null;

        sink.dispatch(event(LogLevel.WARN, "check-callback-lock"));
        assertTrue(callbackLockFree.get());
    }

    @Test
    public void rejectedPostInCallbackDoesNotLeaveSinkStuck() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        AtomicInteger desiredLevel = new AtomicInteger(LogLevel.DEBUG.nativeValue());
        sink.add(e -> {
            LogLevel next = desiredLevel.get() == LogLevel.DEBUG.nativeValue()
                    ? LogLevel.DEBUG
                    : LogLevel.INFO;
            sink.setMinimumLevel(next);
        });
        dispatcher.acceptPosts = false;

        sink.dispatch(event(LogLevel.WARN, "post-fails"));
        assertEquals(1, backend.calls.size());

        dispatcher.acceptPosts = true;
        desiredLevel.set(LogLevel.INFO.nativeValue());
        sink.dispatch(event(LogLevel.WARN, "post-recovers"));
        assertEquals(1, dispatcher.pendingCount());

        dispatcher.drainAll();
        assertEquals(Arrays.asList(
                new ConfigureCall(true, LogLevel.WARN.nativeValue()),
                new ConfigureCall(true, LogLevel.INFO.nativeValue())
        ), backend.calls);
    }

    @Test
    public void runtimeSinkExistsAndRejectsNullMinimumLevel() {
        assertNotNull(QrcodeLog.runtimeSink);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue(), QrcodeLog.setMinimumLevel(null));
    }
}
