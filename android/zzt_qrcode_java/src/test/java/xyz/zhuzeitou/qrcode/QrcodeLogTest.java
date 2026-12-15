package xyz.zhuzeitou.qrcode;

import android.graphics.Bitmap;

import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class QrcodeLogTest {

    private static final class SinkRecord {
        final ManagedLogSink sink;
        final long token;
        final long loggerHandle;
        int minLevel;

        SinkRecord(ManagedLogSink sink, long token, long loggerHandle, int minLevel) {
            this.sink = sink;
            this.token = token;
            this.loggerHandle = loggerHandle;
            this.minLevel = minLevel;
        }
    }

    private static final class FakeSinkBackend implements SinkBackend {
        final Map<Long, SinkRecord> activeSinks = new HashMap<>();
        final ArrayDeque<SinkRecord> pendingDestroy = new ArrayDeque<>();
        long nextSinkId = 1L;
        int addCalls;
        int removeCalls;
        int setLevelCalls;
        int lastMinLevel = -1;
        int nextAddError;
        int nextRemoveError;
        int nextSetLevelError;
        boolean delayDestroyInCallback;
        Runnable onAdd;
        Runnable onRemove;
        private int callbackDepth;

        @Override
        public int addSink(ManagedLogSink sink, long token, int minLevel, long[] outId) {
            addCalls++;
            lastMinLevel = minLevel;
            if (onAdd != null) {
                onAdd.run();
            }
            if (nextAddError != 0) {
                return nextAddError;
            }
            long id;
            synchronized (this) {
                id = nextSinkId++;
                activeSinks.put(id, new SinkRecord(sink, token, 0L, minLevel));
            }
            outId[0] = id;
            return 0;
        }

        @Override
        public int removeSink(long sinkId) {
            removeCalls++;
            if (onRemove != null) {
                onRemove.run();
            }
            if (nextRemoveError != 0) {
                return nextRemoveError;
            }
            SinkRecord removed;
            boolean defer;
            synchronized (this) {
                removed = activeSinks.remove(sinkId);
                if (removed == null) {
                    return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
                }
                defer = delayDestroyInCallback && callbackDepth > 0;
                if (defer) {
                    pendingDestroy.addLast(removed);
                }
            }
            if (!defer) {
                removed.sink.onNativeSinkDestroyed(removed.token);
            }
            return 0;
        }

        @Override
        public int setSinkLevel(long sinkId, int minLevel) {
            setLevelCalls++;
            lastMinLevel = minLevel;
            if (nextSetLevelError != 0) {
                return nextSetLevelError;
            }
            synchronized (this) {
                SinkRecord record = activeSinks.get(sinkId);
                if (record == null) {
                    return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
                }
                record.minLevel = minLevel;
            }
            return 0;
        }

        void dispatchFromNative(
                ManagedLogSink sink,
                int level,
                int errorCode,
                long detectorId,
                long resultId,
                String operation,
                String message
        ) {
            synchronized (this) {
                callbackDepth++;
            }
            try {
                sink.dispatchFromNative(level, errorCode, detectorId, resultId, operation, message);
            } finally {
                List<SinkRecord> toDestroy = null;
                synchronized (this) {
                    if (--callbackDepth == 0 && !pendingDestroy.isEmpty()) {
                        toDestroy = new ArrayList<>(pendingDestroy);
                        pendingDestroy.clear();
                    }
                }
                if (toDestroy != null) {
                    for (SinkRecord record : toDestroy) {
                        record.sink.onNativeSinkDestroyed(record.token);
                    }
                }
            }
        }
    }

    private static final class ManualDispatcher implements MainThreadDispatcher {
        boolean mainThread;
        final ArrayDeque<Runnable> queue = new ArrayDeque<>();

        @Override
        public boolean isMainThread() {
            return mainThread;
        }

        @Override
        public boolean post(Runnable task) {
            queue.addLast(task);
            return true;
        }

        void drainAll() {
            int ran = 0;
            while (!queue.isEmpty()) {
                if (ran++ >= 1000) {
                    throw new AssertionError("Exceeded manual dispatch drain limit");
                }
                queue.pollFirst().run();
            }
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
            return this == other || (other instanceof NamedCallback && Objects.equals(name, ((NamedCallback) other).name));
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(name);
        }
    }

    private static final class FakeLoggerBridge implements NativeBridge {
        final Map<Long, SinkRecord> activeSinks = new HashMap<>();
        final ArrayDeque<SinkRecord> pendingDestroy = new ArrayDeque<>();
        final List<Long> createdLoggers = new CopyOnWriteArrayList<>();
        final List<Long> releasedLoggers = new CopyOnWriteArrayList<>();
        final List<Long> releasedDetectors = new CopyOnWriteArrayList<>();
        final AtomicInteger addSinkCalls = new AtomicInteger();
        final AtomicInteger removeSinkCalls = new AtomicInteger();
        final AtomicInteger inFlightCreates = new AtomicInteger();
        final AtomicBoolean releasedWhileCreateInFlight = new AtomicBoolean();
        final AtomicLong nextLoggerHandle = new AtomicLong(500L);
        final AtomicLong nextDetectorHandle = new AtomicLong(700L);
        final AtomicLong nextSinkId = new AtomicLong(1L);

        int createLoggerError;
        long leakedLoggerHandle;
        int createDetectorError;
        int lastError;
        boolean delayDestroyInCallback;
        volatile Runnable onCreateDetectorWithOptions;
        private int callbackDepth;

        @Override
        public long createDetector() {
            throw new AssertionError("Unexpected createDetector()");
        }

        @Override
        public long createDetectorWithOptions(long loggerHandle, int logFlags) {
            if (loggerHandle != 0L && releasedLoggers.contains(loggerHandle)) {
                throw new AssertionError("createDetectorWithOptions called with released logger " + loggerHandle);
            }
            inFlightCreates.incrementAndGet();
            try {
                lastError = createDetectorError;
                if (createDetectorError != 0) {
                    return 0L;
                }
                long det = nextDetectorHandle.incrementAndGet();
                if (onCreateDetectorWithOptions != null) {
                    onCreateDetectorWithOptions.run();
                }
                return det;
            } finally {
                inFlightCreates.decrementAndGet();
            }
        }

        @Override
        public void releaseDetector(long nativeDetector) {
            releasedDetectors.add(nativeDetector);
        }

        @Override
        public long detectAndDecodePath(long nativeDetector, String path) {
            throw new AssertionError("Unexpected detectAndDecodePath");
        }

        @Override
        public long detectAndDecodeData(long nativeDetector, byte[] data) {
            throw new AssertionError("Unexpected detectAndDecodeData");
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, byte[] pixels, int format, int width, int height, int stride) {
            throw new AssertionError("Unexpected detectAndDecodePixels(byte[])");
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, int[] pixels, int format, int width, int height, int stride) {
            throw new AssertionError("Unexpected detectAndDecodePixels(int[])");
        }

        @Override
        public long detectAndDecodePixels(long nativeDetector, java.nio.ByteBuffer pixels, int format, int width,
                                          int height, int stride, int offset, int length) {
            throw new AssertionError("Unexpected detectAndDecodePixels(ByteBuffer)");
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, byte[] pixels, int format, int width, int height,
                                             int stride, int x, int y, int regionWidth, int regionHeight) {
            throw new AssertionError("Unexpected detectAndDecodePixelsRoi(byte[])");
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, int[] pixels, int format, int width, int height,
                                             int stride, int x, int y, int regionWidth, int regionHeight) {
            throw new AssertionError("Unexpected detectAndDecodePixelsRoi(int[])");
        }

        @Override
        public long detectAndDecodePixelsRoi(long nativeDetector, java.nio.ByteBuffer pixels, int format, int width,
                                             int height, int stride, int offset, int length, int x, int y,
                                             int regionWidth, int regionHeight) {
            throw new AssertionError("Unexpected detectAndDecodePixelsRoi(ByteBuffer)");
        }

        @Override
        public long detectAndDecodeBitmap(long nativeDetector, android.graphics.Bitmap bitmap) {
            throw new AssertionError("Unexpected detectAndDecodeBitmap");
        }

        @Override
        public long detectAndDecodeBitmapRoi(long nativeDetector, android.graphics.Bitmap bitmap, int x, int y,
                                             int regionWidth, int regionHeight) {
            throw new AssertionError("Unexpected detectAndDecodeBitmapRoi");
        }

        @Override
        public boolean isNativeBitmapSupported() {
            return false;
        }

        @Override
        public void releaseResult(long nativeResult) {
            throw new AssertionError("Unexpected releaseResult");
        }

        @Override
        public int getResultSize(long nativeResult) {
            throw new AssertionError("Unexpected getResultSize");
        }

        @Override
        public String getResultText(long nativeResult, int index) {
            throw new AssertionError("Unexpected getResultText");
        }

        @Override
        public float[][] getResultPoints(long nativeResult, int index) {
            throw new AssertionError("Unexpected getResultPoints");
        }

        @Override
        public int getLastError() {
            return lastError;
        }

        @Override
        public void log(LogLevel level, QrcodeResults.QrcodeErrorCode errorCode, String operation, String message) {
        }

        @Override
        public int createLogger(long[] outHandle) {
            if (createLoggerError != 0) {
                outHandle[0] = leakedLoggerHandle;
                return createLoggerError;
            }
            long handle = nextLoggerHandle.incrementAndGet();
            createdLoggers.add(handle);
            outHandle[0] = handle;
            return 0;
        }

        @Override
        public int releaseLogger(long loggerHandle) {
            if (inFlightCreates.get() > 0) {
                releasedWhileCreateInFlight.set(true);
            }
            releasedLoggers.add(loggerHandle);
            return 0;
        }

        @Override
        public int addLogSink(long loggerHandle, Object sink, long lifetimeToken, int minLevel, long[] outSinkId) {
            addSinkCalls.incrementAndGet();
            long id = nextSinkId.incrementAndGet();
            synchronized (this) {
                activeSinks.put(id, new SinkRecord((ManagedLogSink) sink, lifetimeToken, loggerHandle, minLevel));
            }
            outSinkId[0] = id;
            return 0;
        }

        @Override
        public int removeLogSink(long loggerHandle, long sinkId) {
            removeSinkCalls.incrementAndGet();
            SinkRecord removed;
            boolean defer;
            synchronized (this) {
                removed = activeSinks.remove(sinkId);
                if (removed == null || removed.loggerHandle != loggerHandle) {
                    return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
                }
                defer = delayDestroyInCallback && callbackDepth > 0;
                if (defer) {
                    pendingDestroy.addLast(removed);
                }
            }
            if (!defer) {
                removed.sink.onNativeSinkDestroyed(removed.token);
            }
            return 0;
        }

        @Override
        public int setLogSinkLevel(long loggerHandle, long sinkId, int minLevel) {
            synchronized (this) {
                SinkRecord record = activeSinks.get(sinkId);
                if (record == null || record.loggerHandle != loggerHandle) {
                    return QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue();
                }
                record.minLevel = minLevel;
            }
            return 0;
        }

        void dispatchToLogger(long loggerHandle, LogLevel level, String operation, String message, long detectorId) {
            List<SinkRecord> targets = new ArrayList<>();
            synchronized (this) {
                for (SinkRecord record : activeSinks.values()) {
                    if (record.loggerHandle == loggerHandle && level.nativeValue() >= record.minLevel) {
                        targets.add(record);
                    }
                }
                callbackDepth++;
            }
            try {
                for (SinkRecord target : targets) {
                    target.sink.dispatchFromNative(level.nativeValue(), 0, detectorId, 0L, operation, message);
                }
            } finally {
                List<SinkRecord> toDestroy = null;
                synchronized (this) {
                    if (--callbackDepth == 0 && !pendingDestroy.isEmpty()) {
                        toDestroy = new ArrayList<>(pendingDestroy);
                        pendingDestroy.clear();
                    }
                }
                if (toDestroy != null) {
                    for (SinkRecord record : toDestroy) {
                        record.sink.onNativeSinkDestroyed(record.token);
                    }
                }
            }
        }
    }

    private static QrcodeLogEvent event(LogLevel level, String message) {
        return new QrcodeLogEvent(level, QrcodeResults.QrcodeErrorCode.OK, "testOp", message, 11L, 22L);
    }

    private static void assertStaticMethod(
            Class<?> cls,
            boolean expectNative,
            Class<?> returnType,
            String name,
            Class<?>... paramTypes
    ) throws NoSuchMethodException {
        Method method = cls.getDeclaredMethod(name, paramTypes);
        int mods = method.getModifiers();
        assertTrue("Expected static: " + name, Modifier.isStatic(mods));
        assertEquals("Native modifier mismatch for " + name, expectNative, Modifier.isNative(mods));
        assertEquals("Return type mismatch for " + name, returnType, method.getReturnType());
    }

    @Test
    public void nativeLibReflectionMatches24Plus2Contract() throws Exception {
        Class<?> cls = Class.forName("xyz.zhuzeitou.qrcode.NativeLib", false, QrcodeLogTest.class.getClassLoader());
        int nativeCount = 0;
        for (Method m : cls.getDeclaredMethods()) {
            if (Modifier.isNative(m.getModifiers())) {
                nativeCount++;
            }
        }
        assertEquals(24, nativeCount);

        assertStaticMethod(cls, true, long.class, "createDetector");
        assertStaticMethod(cls, true, void.class, "releaseDetector", long.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePath", long.class, String.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodeData", long.class, byte[].class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixels", long.class, byte[].class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixels", long.class, int[].class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixels", long.class, ByteBuffer.class, int.class, int.class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixelsRoi", long.class, byte[].class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixelsRoi", long.class, int[].class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodePixelsRoi", long.class, ByteBuffer.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodeBitmap", long.class, Bitmap.class);
        assertStaticMethod(cls, true, long.class, "detectAndDecodeBitmapRoi", long.class, Bitmap.class, int.class, int.class, int.class, int.class);
        assertStaticMethod(cls, true, boolean.class, "isNativeBitmapSupported");
        assertStaticMethod(cls, true, void.class, "releaseResult", long.class);
        assertStaticMethod(cls, true, int.class, "getResultSize", long.class);
        assertStaticMethod(cls, true, String.class, "getResultText", long.class, int.class);
        assertStaticMethod(cls, true, float[][].class, "getResultPoints", long.class, int.class);
        assertStaticMethod(cls, true, int.class, "getLastError");
        assertStaticMethod(cls, true, long.class, "createDetectorWithOptions", long.class, int.class);
        assertStaticMethod(cls, true, int.class, "createLogger", long[].class);
        assertStaticMethod(cls, true, int.class, "releaseLogger", long.class);
        assertStaticMethod(cls, true, int.class, "addLogSink", long.class, Object.class, long.class, int.class, long[].class);
        assertStaticMethod(cls, true, int.class, "removeLogSink", long.class, long.class);
        assertStaticMethod(cls, true, int.class, "setLogSinkLevel", long.class, long.class, int.class);

        assertStaticMethod(cls, false, void.class, "dispatchLog", Object.class, int.class, int.class, long.class, long.class, String.class, String.class);
        assertStaticMethod(cls, false, void.class, "onLogSinkDestroyed", Object.class, long.class);
    }

    @Test
    public void lazyAddRemoveLevelUpdatesAndNullValidation() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        AtomicInteger quiesced = new AtomicInteger();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher, LogLevel.WARN, quiesced::incrementAndGet);

        sink.add(null);
        sink.addMainThread(null);
        sink.remove(null);
        sink.removeMainThread(null);
        sink.clear();
        sink.clearMainThread();
        assertEquals(0, backend.addCalls);
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue(), sink.setMinimumLevel(null));
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue(), QrcodeLog.setMinimumLevel(null));
        assertNotNull(QrcodeLog.runtimeSink);

        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG));
        assertEquals(0, backend.addCalls);

        NamedCallback directA = new NamedCallback("a");
        NamedCallback directADup = new NamedCallback("a");
        NamedCallback mainB = new NamedCallback("b");
        sink.add(directA);
        sink.add(directADup);
        sink.addMainThread(mainB);
        assertEquals(1, backend.addCalls);
        assertEquals(LogLevel.DEBUG.nativeValue(), backend.lastMinLevel);

        sink.dispatch(event(LogLevel.DEBUG, "msg"));
        assertEquals(1, directA.events.size());
        assertEquals(0, directADup.events.size());

        assertEquals(0, sink.setMinimumLevel(LogLevel.ERROR));
        assertEquals(0, sink.setMinimumLevel(LogLevel.ERROR));
        assertEquals(1, backend.setLevelCalls);
        assertEquals(LogLevel.ERROR.nativeValue(), backend.lastMinLevel);

        sink.remove(new NamedCallback("a"));
        assertEquals(0, backend.removeCalls);
        sink.removeMainThread(mainB);
        dispatcher.drainAll();
        assertTrue(mainB.events.isEmpty());
        assertEquals(1, backend.removeCalls);
        assertTrue(backend.activeSinks.isEmpty());
        assertEquals(1, quiesced.get());
    }

    @Test
    public void backendAddFailureRecoversOnRetry() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);
        NamedCallback cb = new NamedCallback("cb");

        backend.nextAddError = QrcodeResults.QrcodeErrorCode.ERROR_INTERNAL.getValue();
        sink.add(cb);
        assertEquals(1, backend.addCalls);
        assertTrue(backend.activeSinks.isEmpty());

        backend.nextAddError = 0;
        assertEquals(0, sink.setMinimumLevel(LogLevel.DEBUG));
        assertEquals(2, backend.addCalls);
        assertEquals(1, backend.activeSinks.size());

        QrcodeLogEvent debugEvent = event(LogLevel.DEBUG, "ok");
        sink.dispatch(debugEvent);
        assertEquals(Collections.singletonList(debugEvent), cb.events);

        sink.remove(cb);
        assertTrue(backend.activeSinks.isEmpty());
    }

    @Test
    public void dispatchFiltersLevelsMapsNativeEventsAndIsolatesExceptions() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        dispatcher.mainThread = true;
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        List<QrcodeLogEvent> directEvents = new ArrayList<>();
        List<QrcodeLogEvent> mainEvents = new ArrayList<>();
        sink.add(e -> {
            throw new IllegalStateException("direct boom");
        });
        sink.add(e -> {
            throw new AssertionError("direct error");
        });
        sink.add(directEvents::add);
        sink.addMainThread(e -> {
            throw new RuntimeException("main boom");
        });
        sink.addMainThread(mainEvents::add);
        assertEquals(0, sink.setMinimumLevel(LogLevel.INFO));

        sink.dispatch(event(LogLevel.DEBUG, "filtered"));
        backend.dispatchFromNative(sink, -1, 0, 1L, 2L, "bad", "ignored");
        backend.dispatchFromNative(sink, 99, 0, 1L, 2L, "bad", "ignored");
        backend.dispatchFromNative(sink, LogLevel.DEBUG.nativeValue(), 0, 1L, 2L, "filtered", "ignored");
        assertTrue(directEvents.isEmpty());
        assertTrue(mainEvents.isEmpty());

        backend.dispatchFromNative(sink, LogLevel.ERROR.nativeValue(), -999, 0x8000000000000001L, -1L, null, null);
        assertEquals(1, directEvents.size());
        assertEquals(directEvents, mainEvents);
        QrcodeLogEvent mapped = directEvents.get(0);
        assertEquals(LogLevel.ERROR, mapped.getLevel());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_UNKNOWN, mapped.getErrorCode());
        assertEquals("", mapped.getOperation());
        assertEquals("", mapped.getMessage());
        assertEquals(0x8000000000000001L, mapped.getDetectorId());
        assertEquals(-1L, mapped.getResultId());
    }

    @Test
    public void queuedMainThreadCancellationAndCloseDropStaleEvents() {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        AtomicInteger quiesced = new AtomicInteger();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher, LogLevel.WARN, quiesced::incrementAndGet);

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
        sink.removeMainThread(cbA);
        sink.removeMainThread(cbB);
        sink.addMainThread(cbB);

        QrcodeLogEvent e2 = event(LogLevel.ERROR, "e2");
        sink.dispatch(e2);
        dispatcher.drainAll();
        assertTrue(eventsA.isEmpty());
        assertEquals(Collections.singletonList(e2), eventsB);
        assertEquals(Arrays.asList(e1, e2), eventsC);

        sink.dispatch(event(LogLevel.ERROR, "e3"));
        sink.close();
        dispatcher.drainAll();
        assertEquals(Collections.singletonList(e2), eventsB);
        assertEquals(Arrays.asList(e1, e2), eventsC);
        assertEquals(1, quiesced.get());
        assertTrue(backend.activeSinks.isEmpty());
    }

    @Test
    public void reentrantUnsubscribeLevelChangeAndCloseInsideNativeCallback() {
        FakeSinkBackend backend = new FakeSinkBackend();
        backend.delayDestroyInCallback = true;
        ManualDispatcher dispatcher = new ManualDispatcher();
        AtomicInteger quiesced = new AtomicInteger();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher, LogLevel.WARN, quiesced::incrementAndGet);

        List<QrcodeLogEvent> kept = new ArrayList<>();
        AtomicReference<QrcodeLogCallback> firstRef = new AtomicReference<>();
        QrcodeLogCallback first = e -> {
            sink.setMinimumLevel(LogLevel.INFO);
            sink.remove(firstRef.get());
        };
        firstRef.set(first);
        QrcodeLogCallback second = kept::add;

        sink.add(first);
        sink.add(second);
        backend.dispatchFromNative(sink, LogLevel.WARN.nativeValue(), 0, 1L, 0L, "op", "keep");
        assertEquals(1, kept.size());
        assertEquals(1, backend.activeSinks.size());
        assertEquals(LogLevel.INFO.nativeValue(), backend.lastMinLevel);
        assertEquals(0, quiesced.get());

        sink.remove(second);
        assertEquals(1, quiesced.get());
        assertTrue(backend.activeSinks.isEmpty());

        AtomicInteger closedQuiesced = new AtomicInteger();
        ManagedLogSink closeSink = new ManagedLogSink(backend, dispatcher, LogLevel.WARN, closedQuiesced::incrementAndGet);
        closeSink.add(e -> closeSink.close());
        backend.dispatchFromNative(closeSink, LogLevel.WARN.nativeValue(), 0, 1L, 0L, "op", "close");
        assertEquals(1, closedQuiesced.get());
        assertTrue(backend.activeSinks.isEmpty());
    }

    @Test
    public void externalRemoveWaitsForInFlightNativeCallbackWithoutDeadlock() throws Exception {
        CountDownLatch inCallback = new CountDownLatch(1);
        CountDownLatch allowCallbackExit = new CountDownLatch(1);
        CountDownLatch inRemove = new CountDownLatch(1);
        CountDownLatch allowRemoveFinish = new CountDownLatch(1);

        FakeSinkBackend backend = new FakeSinkBackend();
        backend.onRemove = () -> {
            inRemove.countDown();
            try {
                assertTrue(allowRemoveFinish.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        };
        ManualDispatcher dispatcher = new ManualDispatcher();
        AtomicInteger quiesced = new AtomicInteger();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher, LogLevel.WARN, quiesced::incrementAndGet);

        QrcodeLogCallback cb = e -> {
            inCallback.countDown();
            try {
                assertTrue(allowCallbackExit.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
        };
        sink.add(cb);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> dispatchFuture = pool.submit(() -> {
                try {
                    backend.dispatchFromNative(sink, LogLevel.WARN.nativeValue(), 0, 1L, 0L, "op", "inflight");
                } finally {
                    allowRemoveFinish.countDown();
                }
            });
            assertTrue(inCallback.await(5, TimeUnit.SECONDS));

            Future<?> removeFuture = pool.submit(() -> sink.remove(cb));
            assertTrue(inRemove.await(5, TimeUnit.SECONDS));
            assertEquals(0, quiesced.get());

            allowCallbackExit.countDown();
            dispatchFuture.get(5, TimeUnit.SECONDS);
            removeFuture.get(5, TimeUnit.SECONDS);

            assertEquals(1, quiesced.get());
            assertTrue(backend.activeSinks.isEmpty());
        } finally {
            allowCallbackExit.countDown();
            allowRemoveFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void nestedDispatchAcrossTwoSinksAndSelfRecursionSuppression() {
        FakeSinkBackend backend = new FakeSinkBackend();
        backend.delayDestroyInCallback = true;
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink outerSink = new ManagedLogSink(backend, dispatcher);
        ManagedLogSink innerSink = new ManagedLogSink(backend, dispatcher);

        List<String> outerMessages = new ArrayList<>();
        List<String> innerMessages = new ArrayList<>();
        AtomicReference<QrcodeLogCallback> outerCbRef = new AtomicReference<>();
        QrcodeLogCallback outerCb = e -> {
            outerMessages.add(e.getMessage());
            backend.dispatchFromNative(outerSink, LogLevel.ERROR.nativeValue(), 0, 1L, 0L, "op", "self-recurse");
            backend.dispatchFromNative(innerSink, LogLevel.WARN.nativeValue(), 0, 2L, 0L, "op", "nested-inner");
            outerSink.remove(outerCbRef.get());
        };
        outerCbRef.set(outerCb);
        QrcodeLogCallback innerCb = e -> {
            innerMessages.add(e.getMessage());
            innerSink.setMinimumLevel(LogLevel.ERROR);
        };

        outerSink.add(outerCb);
        innerSink.add(innerCb);
        backend.dispatchFromNative(outerSink, LogLevel.WARN.nativeValue(), 0, 1L, 0L, "op", "outer");

        assertEquals(Collections.singletonList("outer"), outerMessages);
        assertEquals(Collections.singletonList("nested-inner"), innerMessages);
        assertEquals(1, backend.activeSinks.size());
        assertEquals(LogLevel.ERROR.nativeValue(), backend.lastMinLevel);
    }

    @Test
    public void dispatchAndBackendCallsDoNotHoldLockAcrossCallbacks() throws Exception {
        FakeSinkBackend backend = new FakeSinkBackend();
        ManualDispatcher dispatcher = new ManualDispatcher();
        ManagedLogSink sink = new ManagedLogSink(backend, dispatcher);

        AtomicBoolean backendLockFree = new AtomicBoolean(false);
        backend.onAdd = () -> {
            CountDownLatch done = new CountDownLatch(1);
            Thread probe = new Thread(() -> {
                sink.dispatch(event(LogLevel.VERBOSE, "probe"));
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
                sink.dispatch(event(LogLevel.VERBOSE, "probe"));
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
        backend.onAdd = null;

        sink.dispatch(event(LogLevel.WARN, "check"));
        assertTrue(callbackLockFree.get());
    }

    @Test
    public void qrcodeLoggerLifecycleInitFailureAndZeroSubscriberClose() {
        FakeLoggerBridge failBridge = new FakeLoggerBridge();
        failBridge.createLoggerError = QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY.getValue();
        failBridge.leakedLoggerHandle = 999L;
        try {
            new QrcodeLogger(LogLevel.WARN, failBridge, new ManualDispatcher());
            fail("Expected QrcodeInitializationException");
        } catch (QrcodeInitializationException e) {
            assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_OUT_OF_MEMORY, e.getErrorCode());
        }
        assertEquals(Collections.singletonList(999L), failBridge.releasedLoggers);

        try {
            new QrcodeLogger(null, new FakeLoggerBridge(), new ManualDispatcher());
            fail("Expected IllegalArgumentException for null minLevel");
        } catch (IllegalArgumentException expected) {
        }

        FakeLoggerBridge bridge = new FakeLoggerBridge();
        QrcodeLogger logger = new QrcodeLogger(LogLevel.VERBOSE, bridge, new ManualDispatcher());
        assertEquals(0, bridge.addSinkCalls.get());
        assertFalse(logger.isClosed());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_ARGUMENT.getValue(), logger.setMinimumLevel(null));

        logger.close();
        assertTrue(logger.isClosed());
        assertEquals(1, bridge.releasedLoggers.size());
        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE.getValue(), logger.setMinimumLevel(LogLevel.INFO));
        logger.add(e -> {});
        assertEquals(0, bridge.addSinkCalls.get());
        logger.close();
        assertEquals(1, bridge.releasedLoggers.size());
    }

    @Test
    public void reentrantLoggerCloseDuringCreateCallbackDefersReleaseUntilBorrowEnds() {
        FakeLoggerBridge bridge = new FakeLoggerBridge();
        bridge.delayDestroyInCallback = true;
        QrcodeLogger logger = new QrcodeLogger(LogLevel.INFO, bridge, new ManualDispatcher());
        List<QrcodeLogEvent> events = new ArrayList<>();
        logger.add(e -> {
            events.add(e);
            logger.close();
            // Native callback and detector borrow are both still active here.
            assertTrue(bridge.releasedLoggers.isEmpty());
        });

        bridge.onCreateDetectorWithOptions = () ->
                bridge.dispatchToLogger(501L, LogLevel.INFO, "zzt_qrcode_create_detector", "detector created", 88L);

        try (QrcodeDetector detector = new QrcodeDetector(bridge, Runnable::run, new QrcodeDetectorOptions(logger, false))) {
            assertNotNull(detector);
            assertTrue(logger.isClosed());
            assertEquals(1, events.size());
            assertEquals(88L, events.get(0).getDetectorId());
            assertEquals(Collections.singletonList(501L), bridge.releasedLoggers);
            assertFalse(bridge.releasedWhileCreateInFlight.get());
        }
        assertEquals(1, bridge.releasedDetectors.size());
    }

    @Test
    public void concurrentLoggerCloseAndDetectorCreationNeverUsesReleasedHandle() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int iter = 0; iter < 50; iter++) {
                FakeLoggerBridge bridge = new FakeLoggerBridge();
                QrcodeLogger logger = new QrcodeLogger(LogLevel.WARN, bridge, new ManualDispatcher());
                long expectedHandle = bridge.createdLoggers.get(0);
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger created = new AtomicInteger();
                AtomicInteger rejected = new AtomicInteger();

                Future<?> creator = pool.submit(() -> {
                    try {
                        start.await();
                        try (QrcodeDetector detector = new QrcodeDetector(
                                bridge, Runnable::run, new QrcodeDetectorOptions(logger, false))) {
                            assertNotNull(detector);
                            created.incrementAndGet();
                        }
                    } catch (QrcodeInitializationException e) {
                        assertEquals(QrcodeResults.QrcodeErrorCode.ERROR_INVALID_HANDLE, e.getErrorCode());
                        rejected.incrementAndGet();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                });
                Future<?> closer = pool.submit(() -> {
                    try {
                        start.await();
                        logger.close();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                });

                start.countDown();
                creator.get(5, TimeUnit.SECONDS);
                closer.get(5, TimeUnit.SECONDS);

                assertEquals(1, created.get() + rejected.get());
                assertFalse("releaseLogger ran while createDetectorWithOptions was in flight",
                        bridge.releasedWhileCreateInFlight.get());
                assertEquals(Collections.singletonList(expectedHandle), bridge.releasedLoggers);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
