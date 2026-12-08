/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.ConsoleHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.opentest4j.TestAbortedException;

class ScenarioDiagnosticsTest {
    @Test
    void launcherRejectsMissingSkippedAndWrongInvocations() {
        var empty = assertThrows(AssertionError.class,
                () -> ScenarioDiagnostics.execute(selectClass(EmptyProbe.class), null));
        assertTrue(empty.getMessage().contains("must execute the selected test"), empty.getMessage());
        var skipped = assertThrows(AssertionError.class,
                () -> ScenarioDiagnostics.execute(selectMethod(LauncherProbe.class, "skipped"), null));
        assertTrue(skipped.getMessage().contains("must execute the selected test"), skipped.getMessage());
        var wrong = assertThrows(AssertionError.class,
                () -> ScenarioDiagnostics.execute(selectMethod(LauncherProbe.class, "successful"), "wrong-invocation"));
        assertTrue(wrong.getMessage().contains("must execute exactly the selected invocation"), wrong.getMessage());
    }

    public static class EmptyProbe {
    }

    public static class LauncherProbe {
        @Test
        @org.junit.jupiter.api.Disabled("Launcher rejection control")
        void skipped() {
            fail("A disabled invocation must not run");
        }

        @Test
        void successful() {
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"successful", "successful-late", "successful-compact", "successful-debugger",
            "successful-timeout-enabled", "successful-JAVA_TOOL_OPTIONS", "successful-JDK_JAVA_OPTIONS",
            "successful-_JAVA_OPTIONS", "body", "setup", "teardown", "class-teardown", "parent-teardown", "aborted",
            "halt-zero", "halt-failure", "console-change"})
    void isolatedInvocationsRetainDiagnosticsAndRespectTheFinalVerdict(String mode) throws Exception {
        boolean success = mode.startsWith("successful");
        var directory = Files.createTempDirectory(
                Files.createDirectories(Path.of(System.getProperty("project.build.directory", "target"),
                        "test-exception-logs", "scenario-regressions")),
                mode + "-");
        var output = directory.resolve("outer-output.txt");
        var classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                + File.pathSeparator + System.getProperty("jdk.module.path", "");
        var command = new java.util.ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        var debugger = "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:";
        var environmentVariable = mode.endsWith("JAVA_OPTIONS") || mode.endsWith("JAVA_TOOL_OPTIONS")
                ? mode.substring("successful-".length())
                : null;
        if (mode.equals("successful-debugger")) {
            command.add(debugger + "0");
        }
        if (environmentVariable != null) {
            command.add("--add-opens=java.base/java.util=ALL-UNNAMED");
        }
        command.addAll(java.util.List.of("-Dproject.build.directory=" + directory, "-cp", classpath,
                ScenarioDiagnosticsTest.class.getName(), mode, directory.toString()));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        for (var variable : java.util.List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            builder.environment().remove(variable);
        }
        if (environmentVariable != null) {
            builder.environment().put(environmentVariable, debugger + "0 -Xms32m");
        }
        var process = builder.start();
        var drain = new FutureTask<Void>(() -> {
            try (var reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                    var writer = Files.newBufferedWriter(output)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    writer.write(line);
                    writer.newLine();
                    if (environmentVariable != null
                            && line.startsWith("Listening for transport dt_socket at address: ")) {
                        try (var input = process.getOutputStream()) {
                            input.write((line.substring(line.lastIndexOf(' ') + 1) + "\n")
                                    .getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            return null;
        });
        var readerThread = new Thread(drain, "scenario-regression-output");
        readerThread.start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), () -> "Scenario regression hung: " + output);
        } finally {
            if (process.isAlive()) {
                var descendants = process.descendants().toList();
                descendants.forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                process.waitFor();
                descendants.forEach(child -> child.onExit().join());
            }
            readerThread.join();
        }
        drain.get();
        var text = Files.readString(output);
        assertEquals(success ? 0 : 1, process.exitValue(), text);
        assertTrue(text.contains("foreign SDK canary"), text);
        assertFalse(text.contains("strictly verified canary"), text);
        assertTrue(text.contains("unrelated logger canary"), text);
        assertTrue(text.contains("raw stderr canary"), text);
        assertTrue(text.contains("raw stdout canary"), text);
        var traces = text.lines().filter(line -> line.contains("java.lang.IllegalStateException: scenario SDK canary"))
                .count();
        if (success) {
            assertEquals(1, traces, "Only the identical, foreign SDK exception must remain visible:\n" + text);
        } else {
            assertTrue(traces >= 3, "Both child diagnostics and the identical foreign failure must replay:\n" + text);
        }
        if (mode.equals("parent-teardown")) {
            assertTrue(text.contains("deliberate parent teardown failure"), text);
        }
        if (mode.equals("aborted")) {
            assertTrue(text.contains("Isolated scenario aborted"), text);
        }
        if (mode.equals("console-change")) {
            assertTrue(text.contains("Console filter changed during scenario capture"), text);
        }
        var scenarioRoot = directory.resolve("test-exception-logs/scenarios");
        try (var children = Files.list(scenarioRoot)) {
            var invocations = children.toList();
            assertEquals(2, invocations.size(), "Every parameter variant must have its own child");
            for (var invocation : invocations) {
                var journal = Files.readString(invocation.resolve("sdk-diagnostics.log"));
                assertTrue(journal.contains("java.lang.IllegalStateException: scenario SDK canary"), journal);
                assertTrue(journal.contains(Probe.class.getName()), journal);
                assertFalse(journal.contains("foreign SDK canary"), journal);
                assertTrue(Files.readString(invocation.resolve("stdout.txt")).contains("raw stdout canary"));
                assertTrue(Files.readString(invocation.resolve("stderr.txt")).contains("raw stderr canary"));
                if (!mode.startsWith("halt-") && !mode.equals("console-change")) {
                    var result = Files.readString(invocation.resolve("result.properties"));
                    assertTrue(result.contains("invocation="), result);
                    assertTrue(
                            result.contains(mode.equals("parent-teardown")
                                    ? "outcome=successful"
                                    : "outcome="
                                            + (mode.equals("aborted") ? "aborted" : success ? "successful" : "failed")),
                            result);
                } else {
                    assertFalse(Files.exists(invocation.resolve("result.properties")),
                            "An incomplete child must not publish a passing verdict");
                }
            }
        }
        if (success) {
            var variants = Files.readAllLines(directory.resolve("variants.txt"));
            assertEquals(2, variants.size(), variants.toString());
            assertTrue(variants.stream().anyMatch(line -> line.startsWith("false:")), variants.toString());
            assertTrue(variants.stream().anyMatch(line -> line.startsWith("true:")), variants.toString());
            var pids = variants.stream().map(line -> line.split(":")[1]).distinct().toList();
            assertEquals(2, pids.size(), "Each parameter variant must use a distinct JVM");
            assertFalse(pids.contains(Files.readString(directory.resolve("parent-pid.txt"))));
            for (var pid : pids) {
                assertTrue(Files.readString(directory.resolve("nonconsole-" + pid + ".txt"))
                        .contains("scenario SDK canary"), "Non-console handlers must receive captured records");
            }
        }
    }

    @Test
    void journalFailureFailsOpenAndPreservesTheOriginalFilter(@TempDir Path temp) throws Exception {
        var consoleBytes = new ByteArrayOutputStream();
        var console = new ConsoleHandler() {
            {
                setOutputStream(consoleBytes);
            }
        };
        var evaluations = new java.util.concurrent.atomic.AtomicInteger();
        console.setFilter(record -> {
            evaluations.incrementAndGet();
            return !record.getMessage().equals("excluded");
        });
        var journal = temp.resolve("journal.log");
        var stream = new FileOutputStream(journal.toFile());
        var capture = new ScenarioDiagnostics.ChildCapture(stream, "journal-regression", console);
        var first = new LogRecord(Level.WARNING, "retained first diagnostic");
        first.setLoggerName("com.microsoft.copilot.journal-regression");
        first.setThrown(new IllegalStateException("before journal failure"));
        var second = new LogRecord(Level.WARNING, "after journal failure");
        second.setLoggerName(first.getLoggerName());
        second.setThrown(new IllegalStateException("after journal failure"));
        try {
            console.publish(first);
            assertTrue(Files.readString(journal).contains("before journal failure"),
                    "Withholding must wait until the full record is durable");
            assertEquals("", consoleBytes.toString());
            stream.close();
            console.publish(second);
            var excluded = new LogRecord(Level.WARNING, "excluded");
            excluded.setLoggerName(first.getLoggerName());
            excluded.setThrown(new IllegalStateException("must remain excluded"));
            console.publish(excluded);
            assertThrows(IOException.class, capture::close);
            var visible = consoleBytes.toString();
            assertTrue(visible.contains("after journal failure"), visible);
            assertFalse(visible.contains("before journal failure"), visible);
            assertFalse(visible.contains("must remain excluded"), visible);
            assertEquals(3, evaluations.get(), "Each original filter decision must run exactly once");
        } finally {
            stream.close();
            console.close();
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("scenario.probe.mode", args[0]);
        System.setProperty("scenario.probe.directory", args[1]);
        System.setProperty("scenario.probe.parent.pid", Long.toString(ProcessHandle.current().pid()));
        Files.writeString(Path.of(args[1], "parent-pid.txt"), System.getProperty("scenario.probe.parent.pid"));
        var environmentVariable = mode().endsWith("JAVA_OPTIONS") || mode().endsWith("JAVA_TOOL_OPTIONS")
                ? mode().substring("successful-".length())
                : null;
        boolean debugging = mode().equals("successful-debugger") || environmentVariable != null;
        if (debugging) {
            assertTrue(java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                    .anyMatch(argument -> argument.startsWith("-agentlib:jdwp")), "Parent debugger was not enabled");
        }
        if (environmentVariable != null) {
            var port = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)).readLine();
            assertNotNull(port, "The debugger must announce its bound port");
            // Change only this disposable JVM's ProcessBuilder environment.
            // Keep its actual debugger port occupied to detect reinjection.
            var backing = System.getenv().getClass().getDeclaredField("m");
            backing.setAccessible(true);
            @SuppressWarnings("unchecked")
            var environment = (java.util.Map<String, String>) backing.get(System.getenv());
            environment.put(environmentVariable,
                    "-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:" + port + " -Xms32m");
        }
        if (debugging || mode().equals("successful-timeout-enabled")) {
            System.setProperty("junit.jupiter.execution.timeout.mode", "disabled_on_debug");
            System.setProperty("junit.jupiter.execution.timeout.testtemplate.method.default", "1 d");
            System.setProperty("junit.jupiter.execution.timeout.thread.mode.default", "separate_thread");
            System.setProperty("scenario.probe.timeout.disabled", Boolean.toString(debugging));
        }
        var outcome = ScenarioDiagnostics.execute(selectClass(Probe.class), null);
        ExpectedExceptionLogs.runChild(scope -> {
            var logger = Logger.getLogger("com.microsoft.copilot.scenario-regression");
            var expected = ExpectedExceptionLogs.assertThrows(IllegalStateException.class, () -> {
                throw new IllegalStateException("strictly verified canary");
            });
            logger.log(Level.WARNING, "strict capture outside isolated child", expected);
            logger.log(Level.WARNING, "foreign SDK canary", new IllegalStateException("scenario SDK canary"));
        });
        if (!outcome.equals("successful")) {
            throw new AssertionError("Regression fixture outcome: " + outcome);
        }
    }

    @ExtendWith(ParentTeardown.class)
    public static class Probe {
        private int lifecycle;
        private Thread setupThread;

        @BeforeEach
        void setUp() {
            assertEquals(0, lifecycle++);
            setupThread = Thread.currentThread();
            if (mode().equals("successful-compact")) {
                System.setProperty("java.util.logging.SimpleFormatter.format", "%5$s%n");
            }
            if (mode().equals("setup")) {
                emitDiagnostic();
                fail("deliberate setup failure");
            }
        }

        @AfterEach
        void tearDown() {
            if (mode().equals("setup")) {
                return;
            }
            assertEquals(2, lifecycle++);
            if (mode().equals("teardown")) {
                fail("deliberate teardown failure");
            }
        }

        @AfterAll
        static void tearDownClass() {
            if (mode().equals("successful-late") && !Long.toString(ProcessHandle.current().pid())
                    .equals(System.getProperty("scenario.probe.parent.pid"))) {
                emitDiagnostic();
            }
            if (mode().equals("class-teardown")) {
                emitDiagnostic();
                fail("deliberate class teardown failure");
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        @CaptureScenarioDiagnostics
        void originalAssertionsAndLifecycleRunInTheChild(boolean variant) throws Exception {
            assertEquals(1, lifecycle++);
            assertNotEquals(System.getProperty("scenario.probe.parent.pid"),
                    Long.toString(ProcessHandle.current().pid()), "The original body must not execute in its parent");
            assertFalse(
                    java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream().anyMatch(
                            argument -> argument.startsWith("-agentlib:jdwp") || argument.startsWith("-Xrunjdwp:")),
                    "Child must not inherit its parent's debugger listener");
            var timeoutDisabled = System.getProperty("scenario.probe.timeout.disabled");
            if (timeoutDisabled != null) {
                // Jupiter only switches to its timeout worker when timeouts are enabled.
                // This observes the effective timeout mode without racing a real deadline.
                assertEquals(Boolean.parseBoolean(timeoutDisabled), setupThread == Thread.currentThread(),
                        "The child must preserve Jupiter's effective parent timeout mode");
            }
            if (mode().endsWith("JAVA_OPTIONS") || mode().endsWith("JAVA_TOOL_OPTIONS")) {
                var arguments = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments();
                assertEquals(1, arguments.stream().filter("-Xms32m"::equals).count(),
                        "Non-debug environment VM options must be inherited exactly once: " + arguments);
                for (var variable : java.util.List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
                    assertNull(System.getenv(variable), "VM option injection must not reach the child: " + variable);
                }
            }
            var directory = Path.of(System.getProperty("scenario.probe.directory"));
            Files.writeString(directory.resolve("variants.txt"), variant + ":" + ProcessHandle.current().pid() + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            var observer = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    if (record.getThrown() != null) {
                        try {
                            Files.writeString(directory.resolve("nonconsole-" + ProcessHandle.current().pid() + ".txt"),
                                    record.getThrown().toString() + "\n", StandardOpenOption.CREATE,
                                    StandardOpenOption.APPEND);
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    }
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            };
            Logger.getLogger("").addHandler(observer);
            try {
                CompletableFuture.runAsync(Probe::emitDiagnostic).join();
            } finally {
                Logger.getLogger("").removeHandler(observer);
            }
            switch (mode()) {
                case "body" -> fail("deliberate body failure");
                case "aborted" -> throw new TestAbortedException("deliberate assumption abort");
                case "halt-zero" -> Runtime.getRuntime().halt(0);
                case "halt-failure" -> Runtime.getRuntime().halt(17);
                case "console-change" -> {
                    for (var handler : Logger.getLogger("").getHandlers()) {
                        if (handler instanceof java.util.logging.ConsoleHandler) {
                            handler.setFilter(record -> true);
                        }
                    }
                }
                default -> {
                }
            }
        }

        private static void emitDiagnostic() {
            Logger.getLogger("com.microsoft.copilot.scenario-regression").log(Level.WARNING, "scenario diagnostic",
                    new IllegalStateException("scenario SDK canary"));
            Logger.getLogger("not.the.sdk").log(Level.WARNING, "unrelated logger canary",
                    new IllegalStateException("unrelated logger failure"));
            System.err.println("raw stderr canary");
            System.out.println("raw stdout canary");
        }
    }

    public static class ParentTeardown implements AfterEachCallback {
        @Override
        public void afterEach(ExtensionContext context) {
            if (mode().equals("parent-teardown") && Long.toString(ProcessHandle.current().pid())
                    .equals(System.getProperty("scenario.probe.parent.pid"))) {
                fail("deliberate parent teardown failure");
            }
        }
    }

    private static String mode() {
        return System.getProperty("scenario.probe.mode");
    }
}
