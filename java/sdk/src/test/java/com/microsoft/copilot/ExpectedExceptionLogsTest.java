/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.io.FileOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@CaptureExpectedExceptions
class ExpectedExceptionLogsTest {
    @Test
    @CaptureExpectedExceptions(includeRecords = true)
    void recordVerificationRequiresTheOriginalAndSuccessfulIndependentAssertions() {
        var console = new RecordingHandler();
        var scope = new ExpectedExceptionLogs.Scope(console);
        scope.includeRecords = true;
        var original = record(null);
        var identical = record(null);
        var unverified = record(null);
        try {
            for (var entry : List.of(original, identical, unverified)) {
                console.publish(entry);
            }
            scope.verifyRecord(original, () -> assertNull(original.getThrown()));
            assertThrows(AssertionError.class, () -> scope.verifyRecord(unverified,
                    () -> fail("A failed public outcome must not claim its record")));
            var throwableRecord = record(new IllegalArgumentException("not a record-only diagnostic"));
            assertThrows(AssertionError.class, () -> scope.verifyRecord(throwableRecord,
                    () -> fail("Throwable records must still require throwable verification")));
        } finally {
            scope.finish(true);
        }
        assertEquals(List.of(identical, unverified), console.records);
    }

    @Test
    void failedOrUnfinishedRecordScopesReplayClaimedOriginals() {
        var console = new RecordingHandler();
        var original = record(null);
        var scope = new ExpectedExceptionLogs.Scope(console);
        scope.includeRecords = true;
        console.publish(original);
        scope.verifyRecord(original, () -> assertNull(original.getThrown()));
        scope.finish(false);
        assertEquals(List.of(original), console.records);
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 30, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void separateThreadInvocationUsesItsJUnitScope() {
        var failure = ExpectedExceptionLogs.assertThrows(IllegalStateException.class, () -> {
            throw new IllegalStateException("verified timeout-thread failure");
        });
        Logger.getLogger("com.microsoft.copilot.timeout-probe").log(Level.WARNING, "expected failure", failure);
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "failure", "halt", "infrastructure", "missing-witness"})
    void childScopesPreserveDiagnosticsAndOutcomes(String mode, @TempDir Path temp) throws Exception {
        var output = temp.resolve("child-output.txt");
        var classpath = System.getProperty("java.class.path") + java.io.File.pathSeparator
                + System.getProperty("jdk.module.path", "");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dproject.build.directory=" + temp, "-cp", classpath, ExpectedExceptionLogsTest.class.getName(), mode)
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        boolean completed;
        try {
            completed = child.waitFor(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor();
            }
        }
        var text = Files.readString(output);
        assertTrue(completed, text);
        assertEquals(mode.equals("success") ? 0 : mode.equals("halt") ? 17 : 1, child.exitValue(), text);
        if (mode.equals("success") || mode.equals("halt")) {
            assertFalse(text.contains("verified child diagnostic"), text);
        } else {
            assertTrue(text.contains("verified child diagnostic"), text);
        }
        if (mode.equals("infrastructure")) {
            assertTrue(text.contains("Console filter changed during expected-log capture"), text);
        }
        if (mode.equals("missing-witness")) {
            assertTrue(text.contains("Expected fake RPC rejection was not sent: session.connect"), text);
        }
        try (var journals = Files.walk(temp.resolve("test-exception-logs"))) {
            var files = journals.filter(Files::isRegularFile).toList();
            assertEquals(1, files.size());
            assertTrue(Files.readString(files.get(0)).contains("verified child diagnostic"));
        }
    }

    public static void main(String[] args) throws Exception {
        ExpectedExceptionLogs.runChild(scope -> {
            var failure = new IllegalArgumentException("verified child diagnostic");
            scope.expect(failure);
            Logger.getLogger("com.microsoft.copilot.child-probe").log(Level.WARNING, "child diagnostic", failure);
            switch (args[0]) {
                case "halt" -> Runtime.getRuntime().halt(17);
                case "failure" -> throw new IllegalStateException("deliberate child body failure");
                case "infrastructure" -> {
                    for (var handler : Logger.getLogger("").getHandlers()) {
                        if (handler instanceof java.util.logging.ConsoleHandler) {
                            handler.setFilter(record -> true);
                        }
                    }
                }
                case "success" -> {
                }
                case "missing-witness" -> ExpectedExceptionLogs.remoteFailure("session.connect", -32601).verify(() -> {
                });
                default -> throw new IllegalArgumentException(args[0]);
            }
        });
    }

    @Test
    void replayDoesNotEvaluateAStatefulOriginalFilterTwice() {
        var console = new RecordingHandler();
        var evaluations = new java.util.concurrent.atomic.AtomicInteger();
        console.setFilter(record -> evaluations.incrementAndGet() == 1);
        var diagnostic = record(new IllegalStateException("unexpected failure"));
        var scope = new ExpectedExceptionLogs.Scope(console);
        try {
            console.publish(diagnostic);
        } finally {
            scope.finish(false);
        }
        assertEquals(List.of(diagnostic), console.records);
        assertEquals(1, evaluations.get());
    }

    @Test
    void changedConsoleConfigurationFailsOpenWithoutOverwritingTheNewFilter() {
        var console = new RecordingHandler();
        var diagnostic = record(new IllegalStateException("retained failure"));
        var scope = new ExpectedExceptionLogs.Scope(console);
        Filter replacement = record -> true;
        try {
            console.publish(diagnostic);
            console.setFilter(replacement);
            assertThrows(IllegalStateException.class, scope::seal);
            ExpectedExceptionLogs.verifyInlineDiagnostic(Logger.getLogger(ExpectedExceptionLogs.class.getName()),
                    IllegalStateException.class, () -> scope.finish(false),
                    error -> assertEquals("Console filter changed during expected-log capture", error.getMessage()));
        } finally {
            scope.finish(false);
        }
        assertSame(replacement, console.getFilter());
        assertEquals(List.of(diagnostic), console.records);
    }

    @Test
    void journalFailureStopsWithholdingAndRetainsTheWrittenPrefix(@TempDir Path temp) throws Exception {
        var console = new RecordingHandler();
        var file = temp.resolve("journal.log");
        var stream = new FileOutputStream(file.toFile());
        var scope = new ExpectedExceptionLogs.Scope("journal-failure-probe", stream, console);
        var before = record(new IllegalStateException("before journal failure"));
        var after = record(new IllegalStateException("after journal failure"));
        try {
            console.publish(before);
            assertTrue(Files.readString(file).contains("before journal failure"));
            stream.close();
            console.publish(after);
            assertEquals(List.of(after), console.records);
            var failure = assertThrows(UncheckedIOException.class, scope::seal);
            ExpectedExceptionLogs.expectVerified(failure);
            assertEquals(1, failure.getCause().getSuppressed().length);
            ExpectedExceptionLogs.verify(failure.getCause().getSuppressed()[0],
                    () -> assertInstanceOf(java.io.IOException.class, failure.getCause().getSuppressed()[0]));
        } finally {
            scope.finish(false);
        }
        assertEquals(List.of(after, before), console.records);
    }

    @Test
    void inlineDiagnosticRequiresOneOwnedFailureAndItsOutcomeAssertions() {
        var logger = Logger.getLogger("com.microsoft.copilot.inline-probe." + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        var expected = new IllegalStateException("inline failure");
        ExpectedExceptionLogs.verifyInlineDiagnostic(logger, IllegalStateException.class, () -> {
            CompletableFuture.runAsync(
                    () -> logger.log(Level.WARNING, "foreign failure", new IllegalStateException("inline failure")))
                    .join();
            logger.log(Level.WARNING, "owned failure", expected);
        }, actual -> assertSame(expected, actual));
        assertThrows(AssertionError.class,
                () -> ExpectedExceptionLogs.verifyInlineDiagnostic(logger, IllegalStateException.class, () -> {
                    logger.log(Level.WARNING, "first", expected);
                    logger.log(Level.WARNING, "second", new IllegalStateException("unexpected failure"));
                }, actual -> fail("An ambiguous operation must not reach verification")));
        assertThrows(AssertionError.class,
                () -> ExpectedExceptionLogs.verifyInlineDiagnostic(logger, IllegalStateException.class, () -> {
                    logger.log(Level.WARNING, "expected", expected);
                    fail("broken public outcome");
                }, actual -> fail("A failed operation must not reach verification")));
    }

    @Test
    void interruptedProducerKeepsItsInterruptAndDurableJournal() {
        var console = new RecordingHandler();
        var scope = new ExpectedExceptionLogs.Scope(console);
        var failure = new IllegalStateException("interrupted operation");
        try {
            Thread.currentThread().interrupt();
            console.publish(record(failure));
            scope.expect(failure);
            assertDoesNotThrow(scope::seal);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
            scope.finish(true);
        }
        assertTrue(console.records.isEmpty(), console.records.toString());
    }

    @Test
    void remoteRejectionRequiresItsOwnTokenCodeAndSuccessfulOutcome() {
        var console = new RecordingHandler();
        var scope = new ExpectedExceptionLogs.Scope(console);
        var expected = new ExpectedExceptionLogs.RemoteFailure(scope, "session.sendAndWait", -32601);
        var other = new ExpectedExceptionLogs.RemoteFailure(scope, "session.sendAndWait", -32601);
        var wrongCode = record(new JsonRpcException(-32603, "same error", expected.data()));
        var unverified = record(new JsonRpcException(-32601, "same error", other.data()));
        try {
            console.publish(record(new JsonRpcException(-32601, "same error", expected.data())));
            console.publish(wrongCode);
            console.publish(unverified);
            expected.replyTo(this, "1", "session.sendAndWait", () -> {
            });
            expected.verify(() -> assertEquals(2, 1 + 1));
            other.replyTo(this, "1", "session.sendAndWait", () -> {
            });
            assertThrows(AssertionError.class, () -> other.verify(() -> fail("broken fallback")));
            assertThrows(AssertionError.class, () -> expected.replyTo(this, "2", "session.sendAndWait", () -> {
            }));
        } finally {
            scope.finish(true);
        }
        assertEquals(List.of(wrongCode, unverified), console.records);
    }

    @Test
    void sealedScopeCannotHideLateProducerDiagnostics() {
        var console = new RecordingHandler();
        var scope = new ExpectedExceptionLogs.Scope(console);
        var failure = new IllegalStateException("expected");
        try {
            scope.expect(failure);
            scope.seal();
            console.publish(record(failure));
        } finally {
            scope.finish(true);
        }
        assertEquals(1, console.records.size());
    }

    @Test
    void verifiedExceptionIsQuietAcrossThreads() {
        var console = new RecordingHandler();
        var failure = new IllegalArgumentException("expected rejection");
        var scope = new ExpectedExceptionLogs.Scope(console);
        try {
            CompletableFuture.runAsync(() -> console.publish(record(new CompletionException(failure)))).join();
            scope.expect(new ExecutionException(failure));
        } finally {
            scope.finish(true);
        }
        assertTrue(console.records.isEmpty(), console.records.toString());
    }

    @Test
    void unrelatedErrorsAndCombinedCleanupFailuresRemainVisible() {
        var console = new RecordingHandler();
        var expected = new IllegalArgumentException("same message");
        var unrelated = record(new IllegalArgumentException("same message"));
        var combined = new CompletionException(expected);
        combined.addSuppressed(new IllegalStateException("unexpected cleanup failure"));
        var cleanup = record(combined);
        var warning = record(null);
        var scope = new ExpectedExceptionLogs.Scope(console);
        try {
            console.publish(record(expected));
            console.publish(unrelated);
            console.publish(cleanup);
            console.publish(warning);
            scope.expect(expected);
        } finally {
            scope.finish(true);
        }
        assertEquals(List.of(warning, unrelated, cleanup), console.records);
    }

    @Test
    void failedTestReplaysEvenVerifiedDiagnostics() {
        var console = new RecordingHandler();
        var logger = Logger.getLogger("com.microsoft.copilot.failure-probe." + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.addHandler(console);
        var expected = new IllegalArgumentException("expected rejection");
        var scope = new ExpectedExceptionLogs.Scope(console);
        try {
            CompletableFuture.runAsync(() -> publishDiagnostic(logger, expected)).join();
            scope.expect(expected);
        } finally {
            scope.finish(false);
            logger.removeHandler(console);
        }
        assertEquals(1, console.records.size());
        var diagnostic = console.records.get(0);
        assertSame(expected, diagnostic.getThrown());
        assertEquals(ExpectedExceptionLogsTest.class.getName(), diagnostic.getSourceClassName());
        assertEquals("publishDiagnostic", diagnostic.getSourceMethodName());
    }

    @Test
    void suppressedFailuresAreQuietOnlyWhenSeparatelyVerified() {
        var console = new RecordingHandler();
        var expected = new IllegalArgumentException("expected rejection");
        var cleanup = new IllegalStateException("intentional cleanup failure");
        expected.addSuppressed(cleanup);
        var scope = new ExpectedExceptionLogs.Scope(console);
        try {
            console.publish(record(new CompletionException(expected)));
            scope.expect(new ExecutionException(expected));
            scope.expect(cleanup);
        } finally {
            scope.finish(true);
        }
        assertTrue(console.records.isEmpty(), console.records.toString());
    }

    @Test
    void overlappingTestsKeepTheirOwnVerdictsAndRestoreThePreviousFilter() {
        var console = new RecordingHandler();
        Filter previous = record -> !"excluded".equals(record.getMessage());
        console.setFilter(previous);
        var firstFailure = new IllegalArgumentException("first");
        var secondFailure = new IllegalStateException("second");
        var first = new ExpectedExceptionLogs.Scope(console);
        var second = new ExpectedExceptionLogs.Scope(console);
        var secondDiagnostic = record(secondFailure);
        try {
            CompletableFuture.allOf(CompletableFuture.runAsync(() -> console.publish(record(firstFailure))),
                    CompletableFuture.runAsync(() -> console.publish(secondDiagnostic))).join();
            var excluded = record(new IllegalStateException("excluded by original filter"));
            excluded.setMessage("excluded");
            console.publish(excluded);
            first.expect(firstFailure);
            second.expect(secondFailure);
        } finally {
            try {
                first.finish(true);
                assertNotSame(previous, console.getFilter());
            } finally {
                second.finish(false);
            }
        }
        assertEquals(List.of(secondDiagnostic), console.records);
        assertSame(previous, console.getFilter());
        var later = record(new IllegalStateException("after capture"));
        console.publish(later);
        assertEquals(List.of(secondDiagnostic, later), console.records);
    }

    private static LogRecord record(Throwable failure) {
        var record = new LogRecord(Level.WARNING, "operation failed");
        record.setLoggerName(CopilotSession.class.getName());
        record.setThrown(failure);
        return record;
    }

    private static void publishDiagnostic(Logger logger, Throwable failure) {
        logger.log(Level.WARNING, "operation failed", failure);
    }

    private static final class RecordingHandler extends Handler {
        final List<LogRecord> records = new CopyOnWriteArrayList<>();

        @Override
        public void publish(LogRecord record) {
            if (isLoggable(record)) {
                records.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
