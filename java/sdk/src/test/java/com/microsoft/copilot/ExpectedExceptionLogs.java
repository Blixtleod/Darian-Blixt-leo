/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.logging.ConsoleHandler;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.Level;
import java.util.UUID;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.SimpleFormatter;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.junit.jupiter.api.function.Executable;
import java.lang.reflect.Method;

/**
 * Buffers SDK exception records at the console only. Successful tests discard
 * records sharing an exception instance with their assertThrows result;
 * failures replay them. Other handlers, logger levels and production logging
 * are unchanged.
 */
public final class ExpectedExceptionLogs
        implements
            BeforeEachCallback,
            AfterEachCallback,
            TestWatcher,
            AfterAllCallback,
            ParameterResolver,
            InvocationInterceptor {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace
            .create(ExpectedExceptionLogs.class);
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> REPLAYING = ThreadLocal.withInitial(() -> false);

    @Override
    public void beforeEach(ExtensionContext context) {
        context.getRoot().getStore(NAMESPACE).getOrComputeIfAbsent("cleanup", ignored -> new BrokerCleanup(),
                BrokerCleanup.class);
        var scope = new Scope(context.getUniqueId(), Arrays.stream(Logger.getLogger("").getHandlers())
                .filter(ConsoleHandler.class::isInstance).toArray(Handler[]::new));
        var annotation = context.getRequiredTestMethod().getAnnotation(CaptureExpectedExceptions.class);
        if (annotation == null) {
            annotation = context.getRequiredTestClass().getAnnotation(CaptureExpectedExceptions.class);
        }
        scope.includeRecords = annotation != null && annotation.includeRecords();
        context.getStore(NAMESPACE).put("scope", scope);
        CURRENT.set(scope);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        CURRENT.remove();
        var scope = context.getStore(NAMESPACE).get("scope", Scope.class);
        if (scope != null) {
            scope.seal();
        }
    }

    @Override
    public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeInScope(invocation, context);
    }

    @Override
    public void interceptTestTemplateMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeInScope(invocation, context);
    }

    @Override
    public void interceptBeforeEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeInScope(invocation, context);
    }

    @Override
    public void interceptAfterEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeInScope(invocation, context);
    }

    private static void invokeInScope(Invocation<Void> invocation, ExtensionContext context) throws Throwable {
        var previous = CURRENT.get();
        var scope = context.getStore(NAMESPACE).get("scope", Scope.class);
        Assertions.assertNotNull(scope, "Expected-exception scope must be open before the JUnit invocation");
        CURRENT.set(scope);
        try {
            invocation.proceed();
        } finally {
            CURRENT.set(previous);
        }
    }

    @Override
    public void testSuccessful(ExtensionContext context) {
        finish(context, true);
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        finish(context, false);
    }

    @Override
    public void testAborted(ExtensionContext context, Throwable cause) {
        finish(context, false);
    }

    private static void finish(ExtensionContext context, boolean success) {
        Scope scope;
        synchronized (Scope.OPEN) {
            scope = Scope.OPEN.stream().filter(candidate -> candidate.id.equals(context.getUniqueId())).findFirst()
                    .orElse(null);
        }
        if (scope != null) {
            scope.finish(success);
        }
    }

    @Override
    public void afterAll(ExtensionContext context) {
        Scope.releaseUnfinished(context.getUniqueId());
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        return parameter.getParameter().getType() == ExpectedExceptionLogs.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        return this;
    }

    private static final class BrokerCleanup implements ExtensionContext.Store.CloseableResource, AutoCloseable {
        @Override
        public void close() {
            Scope.releaseUnfinished("");
        }
    }

    /**
     * Asserts and registers the actual exception, preserving JUnit failure
     * behavior.
     */
    public static <T extends Throwable> T assertThrows(Class<T> expectedType, Executable operation) {
        return assertThrows(expectedType, operation, null);
    }

    /**
     * Asserts and registers the actual exception with a JUnit assertion message.
     */
    public static <T extends Throwable> T assertThrows(Class<T> expectedType, Executable operation, String message) {
        var scope = CURRENT.get();
        if (scope == null) {
            throw new IllegalStateException("ExpectedExceptionLogs must be registered for this test");
        }
        T failure = Assertions.assertThrows(expectedType, operation, message);
        scope.expect(failure);
        return failure;
    }

    /** Registers an additional exception only after the test has verified it. */
    static void expectVerified(Throwable failure) {
        var scope = CURRENT.get();
        if (scope == null) {
            throw new IllegalStateException("ExpectedExceptionLogs must be registered for this test");
        }
        scope.expect(failure);
    }

    /** Registers an injected failure only after its outcome assertions succeed. */
    public static void verify(Throwable failure, Executable assertions) {
        Assertions.assertDoesNotThrow(assertions);
        expectVerified(failure);
    }

    /**
     * Verifies an original, nonthrowable SDK record after its public outcome.
     *
     * @param record
     *            the actual record received by a fixture-owned observer
     * @param assertions
     *            independent record and outcome assertions
     */
    public static void verifyRecord(LogRecord record, Executable assertions) {
        var scope = CURRENT.get();
        Assertions.assertNotNull(scope, "ExpectedExceptionLogs must be registered for this test");
        scope.verifyRecord(record, assertions);
    }

    /**
     * Verifies one SDK-created failure logged synchronously by the supplied
     * operation. Other threads and unrelated logger records cannot become expected.
     */
    public static <T extends Throwable> void verifyInlineDiagnostic(Logger logger, Class<T> type, Executable operation,
            Consumer<T> assertions) {
        verifyThreadDiagnostic(logger, Thread.currentThread(), type, operation, assertions);
    }

    /**
     * Verifies one SDK-created failure on a fixture-owned, unshared thread. The
     * operation must await its actual reply or producer completion.
     */
    public static <T extends Throwable> void verifyThreadDiagnostic(Logger logger, Thread thread, Class<T> type,
            Executable operation, Consumer<T> assertions) {
        Assertions.assertNotNull(CURRENT.get(), "ExpectedExceptionLogs must be registered for this test");
        var failures = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        var observer = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (Thread.currentThread() == thread && record.getThrown() != null) {
                    failures.add(record.getThrown());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(observer);
        try {
            Assertions.assertDoesNotThrow(operation);
            Assertions.assertEquals(1, failures.size(), "The owned inline operation must log exactly one failure");
            var actual = failures.get(0);
            var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
            while (actual != null && !type.isInstance(actual) && seen.add(actual)) {
                actual = actual.getCause();
            }
            assertions.accept(Assertions.assertInstanceOf(type, actual));
            expectVerified(failures.get(0));
        } finally {
            logger.removeHandler(observer);
        }
    }

    @FunctionalInterface
    interface ChildBody {
        void run(Scope scope) throws Exception;
    }

    static void runChild(ChildBody body) throws Exception {
        var previous = CURRENT.get();
        var scope = new Scope("child-" + ProcessHandle.current().pid(),
                Arrays.stream(Logger.getLogger("").getHandlers()).filter(ConsoleHandler.class::isInstance)
                        .toArray(Handler[]::new));
        CURRENT.set(scope);
        boolean success = false;
        try {
            body.run(scope);
            scope.seal();
            success = true;
        } finally {
            CURRENT.set(previous);
            scope.finish(success);
        }
    }

    /** Creates an unverified expectation for one synthetic remote rejection. */
    public static RemoteFailure remoteFailure(String method, int code) {
        var scope = CURRENT.get();
        if (scope == null) {
            throw new IllegalStateException("ExpectedExceptionLogs must be registered for this test");
        }
        return new RemoteFailure(scope, method, code);
    }

    /**
     * Test-owned correlation for an exception consumed by compatibility fallback.
     */
    public static final class RemoteFailure {
        private final Scope scope;
        private final String method;
        private final int code;
        private final String token = UUID.randomUUID().toString();
        private final CompletableFuture<Void> sent = new CompletableFuture<>();
        private boolean claimed;

        RemoteFailure(Scope scope, String method, int code) {
            this.scope = scope;
            this.method = method;
            this.code = code;
        }

        /** Data for this one synthetic error response; never used with real servers. */
        public JsonNode data() {
            return JsonRpcClient.getObjectMapper().createObjectNode().put("_javaTestExpectedError", token);
        }

        /** Sends one rejection after checking its test-owned request witness. */
        public synchronized void replyTo(Object connection, String id, String actualMethod, Executable sender) {
            Assertions.assertNotNull(connection);
            Assertions.assertNotNull(id);
            Assertions.assertEquals(method, actualMethod);
            Assertions.assertFalse(claimed, "A remote failure token must not be reused");
            claimed = true;
            try {
                Assertions.assertDoesNotThrow(sender);
                sent.complete(null);
            } catch (RuntimeException | Error failure) {
                sent.completeExceptionally(failure);
                throw failure;
            }
        }

        /** Requires a sent rejection and successful behavioral assertions. */
        public void verify(Executable assertions) {
            Assertions.assertDoesNotThrow(assertions);
            synchronized (this) {
                Assertions.assertTrue(claimed, "Expected fake RPC rejection was not sent: " + method);
            }
            sent.join();
            synchronized (scope) {
                scope.remote.add(this);
            }
        }

        private boolean matches(Throwable failure) {
            return failure instanceof JsonRpcException rpc && rpc.getCode() == code && rpc.getData() != null
                    && token.equals(rpc.getData().path("_javaTestExpectedError").asText());
        }
    }

    static final class Scope {
        private static final Set<Scope> OPEN = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<ConsoleCapture> captures = new ArrayList<>();
        private final Set<Throwable> expected = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<LogRecord> expectedRecords = Collections.newSetFromMap(new IdentityHashMap<>());
        boolean includeRecords;
        private final List<RemoteFailure> remote = new ArrayList<>();
        private final String id;
        private final FileOutputStream journal;
        private IOException journalFailure;
        private boolean failed;
        private volatile boolean finished;
        private volatile boolean sealed;

        Scope(Handler... handlers) {
            this("capture-test-" + UUID.randomUUID(), handlers);
        }

        Scope(String id, Handler... handlers) {
            this(id, openJournal(), handlers);
        }

        private static FileOutputStream openJournal() {
            try {
                var directory = Path.of(System.getProperty("project.build.directory", "target"), "test-exception-logs",
                        Long.toString(ProcessHandle.current().pid()));
                Files.createDirectories(directory);
                var file = Files.createFile(directory.resolve(UUID.randomUUID() + ".log"));
                // FileChannel closes itself when an interruption test logs on its
                // interrupted thread. FileOutputStream preserves that thread's flag.
                return new FileOutputStream(file.toFile());
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot create exception diagnostic journal", failure);
            }
        }

        Scope(String id, FileOutputStream journal, Handler... handlers) {
            this.id = id;
            this.journal = journal;
            synchronized (OPEN) {
                OPEN.add(this);
            }
            for (var handler : handlers) {
                // ConsoleHandler publishes under its monitor; keep the same lock order.
                synchronized (handler) {
                    var capture = handler.getFilter() instanceof ConsoleCapture existing
                            ? existing
                            : new ConsoleCapture(handler, handler.getFilter());
                    synchronized (capture) {
                        capture.active.add(this);
                    }
                    handler.setFilter(capture);
                    captures.add(capture);
                }
            }
        }

        synchronized void expect(Throwable failure) {
            while (failure != null && expected.add(failure)) {
                failure = failure.getCause();
            }
        }

        synchronized void verifyRecord(LogRecord record, Executable assertions) {
            Assertions.assertTrue(includeRecords, "Nonthrowable records require includeRecords=true");
            Assertions.assertNotNull(record);
            Assertions.assertNull(record.getThrown(), "Throwable records require exception verification");
            Assertions.assertDoesNotThrow(assertions);
            expectedRecords.add(record);
        }

        synchronized boolean retain(LogRecord record, long sequence, List<Scope> candidates) {
            if (sealed || journalFailure != null) {
                return false;
            }
            try {
                journal.write(("Invocation: " + id + "\nSequence: " + sequence + "\nCandidate invocations: "
                        + candidates.stream().map(scope -> scope.id).toList() + "\n"
                        + new SimpleFormatter().format(record)).getBytes(StandardCharsets.UTF_8));
                journal.getFD().sync();
                return true;
            } catch (IOException failure) {
                if (journalFailure == null) {
                    journalFailure = failure;
                } else if (journalFailure != failure) {
                    journalFailure.addSuppressed(failure);
                }
                return false;
            }
        }

        synchronized void seal() {
            if (!sealed) {
                sealed = true;
                try (journal) {
                    journal.getFD().sync();
                } catch (IOException failure) {
                    if (journalFailure == null) {
                        journalFailure = failure;
                    } else if (journalFailure != failure) {
                        journalFailure.addSuppressed(failure);
                    }
                }
            }
            for (var capture : captures) {
                if (capture.handler.getFilter() != capture) {
                    throw new IllegalStateException("Console filter changed during expected-log capture");
                }
            }
            if (journalFailure != null) {
                throw new UncheckedIOException("Exception diagnostic journal failed", journalFailure);
            }
        }

        static void releaseUnfinished(String classId) {
            List<Scope> remaining;
            synchronized (OPEN) {
                remaining = OPEN.stream().filter(scope -> scope.id.startsWith(classId)).toList();
            }
            remaining.forEach(scope -> scope.finish(false));
        }

        void finish(boolean success) {
            if (finished) {
                return;
            }
            try {
                seal();
            } catch (RuntimeException failure) {
                success = false;
                Logger.getLogger(ExpectedExceptionLogs.class.getName()).log(Level.SEVERE,
                        "Expected-exception capture failed", failure);
            }
            failed = !success;
            finished = true;
            for (var capture : captures) {
                List<LogRecord> replay = new ArrayList<>();
                synchronized (capture.handler) {
                    synchronized (capture) {
                        capture.active.remove(this);
                        var pending = capture.pending.iterator();
                        while (pending.hasNext()) {
                            var entry = pending.next();
                            if (!entry.scopes().stream().allMatch(scope -> scope.finished)) {
                                continue;
                            }
                            var owners = entry.scopes().stream().filter(scope -> scope.matches(entry.record()))
                                    .toList();
                            if (owners.isEmpty() || owners.stream().anyMatch(scope -> scope.failed)) {
                                replay.add(entry.record());
                            }
                            pending.remove();
                        }
                        if (capture.active.isEmpty() && capture.handler.getFilter() == capture) {
                            capture.handler.setFilter(capture.previous);
                        }
                    }
                }
                REPLAYING.set(true);
                try {
                    for (var record : replay) {
                        synchronized (capture.handler) {
                            // The original filter already accepted this exact record.
                            var filter = capture.handler.getFilter();
                            capture.handler.setFilter(null);
                            try {
                                capture.handler.publish(record);
                            } finally {
                                capture.handler.setFilter(filter);
                            }
                        }
                    }
                } finally {
                    REPLAYING.remove();
                }
            }
            synchronized (OPEN) {
                OPEN.remove(this);
            }
        }

        private synchronized boolean matches(LogRecord record) {
            return record.getThrown() == null ? expectedRecords.contains(record) : matches(record.getThrown());
        }

        private boolean matches(Throwable failure) {
            if (hasUnverifiedSuppressed(failure,
                    Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>()))) {
                return false;
            }
            var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
            boolean matched = false;
            while (failure != null && seen.add(failure)) {
                matched |= expected.contains(failure);
                for (var rejection : remote) {
                    matched |= rejection.matches(failure);
                }
                failure = failure.getCause();
            }
            return matched;
        }

        private boolean hasUnverifiedSuppressed(Throwable failure, Set<Throwable> seen) {
            if (failure == null || !seen.add(failure)) {
                return false;
            }
            for (var suppressed : failure.getSuppressed()) {
                // A verified error must not conceal an additional cleanup failure.
                if (!expected.contains(suppressed) || hasUnverifiedSuppressed(suppressed, seen)) {
                    return true;
                }
            }
            return hasUnverifiedSuppressed(failure.getCause(), seen);
        }
    }

    private record Pending(LogRecord record, List<Scope> scopes) {
    }

    private static final class ConsoleCapture implements Filter {
        private final Handler handler;
        private final Filter previous;
        private final List<Scope> active = new ArrayList<>();
        private final List<Pending> pending = new ArrayList<>();
        private long sequence;

        private ConsoleCapture(Handler handler, Filter previous) {
            this.handler = handler;
            this.previous = previous;
        }

        @Override
        public boolean isLoggable(LogRecord record) {
            if (previous != null && !previous.isLoggable(record)) {
                return false;
            }
            if (REPLAYING.get() || record.getLoggerName() == null
                    || !record.getLoggerName().startsWith("com.microsoft.copilot.")) {
                return true;
            }
            synchronized (this) {
                var candidates = active.stream()
                        .filter(scope -> !scope.sealed && (record.getThrown() != null || scope.includeRecords))
                        .toList();
                if (candidates.isEmpty()) {
                    return true;
                }
                // Async RPC/event threads have no JUnit context. Retain all possible
                // owners, then match the actual asserted Throwable by identity.
                // Resolve JUL's lazy caller information on the producer thread.
                record.getSourceClassName();
                boolean retained = true;
                long recordSequence = ++sequence;
                for (var scope : candidates) {
                    retained &= scope.retain(record, recordSequence, candidates);
                }
                if (!retained) {
                    return true;
                }
                pending.add(new Pending(record, candidates));
                return false;
            }
        }
    }
}
