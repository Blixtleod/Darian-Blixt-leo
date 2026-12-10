/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectUniqueId;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.ConsoleHandler;
import java.util.logging.Filter;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.junit.jupiter.api.extension.TestWatcher;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.EngineFilter;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.opentest4j.TestAbortedException;

/**
 * Test-only, process-owned counterpart to strict exception capture. Children
 * inherit permitted VM options once, excluding debugger agents, while
 * preserving the parent's effective debug-disabled timeout policy.
 */
public final class ScenarioDiagnostics implements BeforeEachCallback, InvocationInterceptor, TestWatcher {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace
            .create(ScenarioDiagnostics.class);
    private static String childInvocation;

    @Override
    public void beforeEach(ExtensionContext context) {
        var method = context.getRequiredTestMethod();
        assertTrue(
                org.junit.platform.commons.support.AnnotationSupport.isAnnotated(method,
                        org.junit.jupiter.api.Test.class)
                        || org.junit.platform.commons.support.AnnotationSupport.isAnnotated(method,
                                org.junit.jupiter.api.TestTemplate.class),
                "Scenario capture requires @Test or @TestTemplate (including @ParameterizedTest), not a factory");
    }

    @Override
    public void interceptBeforeEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeLifecycle(invocation);
    }

    @Override
    public void interceptAfterEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeLifecycle(invocation);
    }

    private static void invokeLifecycle(Invocation<Void> invocation) throws Throwable {
        if (childInvocation == null) {
            invocation.skip();
        } else {
            invocation.proceed();
        }
    }

    @Override
    public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeTest(invocation, context);
    }

    @Override
    public void interceptTestTemplateMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
            ExtensionContext context) throws Throwable {
        invokeTest(invocation, context);
    }

    private static void invokeTest(Invocation<Void> invocation, ExtensionContext context) throws Throwable {
        if (childInvocation != null) {
            assertEquals(childInvocation, context.getUniqueId(), "The child must run exactly its selected invocation");
            invocation.proceed();
            return;
        }
        invocation.skip();
        var directory = Files.createTempDirectory(Files.createDirectories(
                Path.of(System.getProperty("project.build.directory", "target"), "test-exception-logs", "scenarios")),
                "invocation-");
        var pending = new PendingOutput(directory);
        context.getRoot().getStore(NAMESPACE).put(context.getUniqueId(), pending);
        context.publishReportEntry("scenario-diagnostics", directory.toAbsolutePath().toString());
        var properties = new Properties();
        properties.putAll(System.getProperties());
        for (var key : List.of("java.class.path", "jdk.module.path", "jdk.module.main", "sun.java.command")) {
            properties.remove(key);
        }
        for (var key : List.of("junit.jupiter.testinstance.lifecycle.default",
                "junit.jupiter.extensions.autodetection.enabled", "junit.jupiter.execution.timeout.default",
                "junit.jupiter.execution.timeout.testable.method.default",
                "junit.jupiter.execution.timeout.test.method.default",
                "junit.jupiter.execution.timeout.testtemplate.method.default",
                "junit.jupiter.execution.timeout.lifecycle.method.default",
                "junit.jupiter.execution.timeout.beforeall.method.default",
                "junit.jupiter.execution.timeout.beforeeach.method.default",
                "junit.jupiter.execution.timeout.aftereach.method.default",
                "junit.jupiter.execution.timeout.afterall.method.default",
                "junit.jupiter.execution.timeout.thread.mode.default", "junit.jupiter.execution.timeout.mode")) {
            context.getConfigurationParameter(key).ifPresent(value -> properties.setProperty(key, value));
        }
        Throwable failure = null;
        try {
            runChild(context.getUniqueId(), directory, properties);
        } catch (Throwable error) {
            failure = error;
            throw error;
        } finally {
            try {
                pending.read(failure == null);
            } catch (IOException error) {
                if (failure != null) {
                    failure.addSuppressed(error);
                } else {
                    throw error;
                }
            }
        }
    }

    private static void runChild(String id, Path directory, Properties properties) throws Exception {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        // The child uses the test classpath, not Surefire's patched-module launch.
        var moduleOptions = Set.of("--module-path", "-p", "--upgrade-module-path", "--patch-module", "--add-modules",
                "--limit-modules", "--add-reads", "--add-opens", "--add-exports");
        var arguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
        for (int i = 0; i < arguments.size(); i++) {
            var argument = arguments.get(i);
            var option = argument.split("=", 2)[0];
            if (moduleOptions.contains(option)) {
                if (!argument.contains("=")) {
                    i++;
                }
            } else if (argument.startsWith("-agentlib:jdwp") || argument.startsWith("-Xrunjdwp")) {
                // Jupiter evaluates this mode per JVM; preserve the debug parent's
                // effective timeout policy even though its child has no debugger.
                if ("disabled_on_debug".equals(properties.getProperty("junit.jupiter.execution.timeout.mode"))) {
                    properties.setProperty("junit.jupiter.execution.timeout.mode", "disabled");
                }
            } else {
                command.add(argument);
            }
        }
        command.addAll(List.of("-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                        + File.pathSeparator + System.getProperty("jdk.module.path", ""),
                ScenarioDiagnostics.class.getName(), id, directory.toAbsolutePath().toString()));
        var builder = new ProcessBuilder(command).redirectOutput(directory.resolve("stdout.txt").toFile())
                .redirectError(directory.resolve("stderr.txt").toFile());
        // MXBean arguments already include these options. Reapplying them would
        // duplicate agents and restore the debugger listener that was filtered out.
        for (var variable : List.of("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")) {
            builder.environment().remove(variable);
        }
        var child = builder.start();
        var supplyProperties = new FutureTask<Void>(() -> {
            try (var input = child.getOutputStream()) {
                properties.store(input, null);
            }
            return null;
        });
        var inputWriter = new Thread(supplyProperties, "scenario-child-properties");
        try {
            inputWriter.start();
            assertTrue(child.waitFor(180, TimeUnit.SECONDS),
                    () -> "Isolated scenario did not exit; diagnostics: " + directory);
        } finally {
            boolean interrupted = Thread.interrupted();
            if (child.isAlive()) {
                var descendants = child.descendants().toList();
                descendants.forEach(ProcessHandle::destroyForcibly);
                child.destroyForcibly();
                while (child.isAlive()) {
                    try {
                        child.waitFor();
                    } catch (InterruptedException failure) {
                        interrupted = true;
                    }
                }
                descendants.forEach(process -> process.onExit().join());
            }
            while (inputWriter.isAlive()) {
                try {
                    inputWriter.join();
                } catch (InterruptedException failure) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        supplyProperties.get();
        var result = new Properties();
        try (var input = Files.newInputStream(directory.resolve("result.properties"))) {
            result.load(input);
        }
        assertEquals(id, result.getProperty("invocation"), "The child must report the selected JUnit invocation");
        var outcome = result.getProperty("outcome");
        assertEquals("failed".equals(outcome) ? 1 : 0, child.exitValue(),
                () -> "Isolated scenario exited abnormally; diagnostics: " + directory);
        if ("aborted".equals(outcome)) {
            throw new TestAbortedException("Isolated scenario aborted; diagnostics: " + directory);
        }
        assertEquals("successful", outcome, () -> "Isolated scenario failed; diagnostics: " + directory);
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
        var pending = context.getRoot().getStore(NAMESPACE).get(context.getUniqueId(), PendingOutput.class);
        if (pending != null) {
            pending.finish(success);
        }
    }

    private static final class PendingOutput implements ExtensionContext.Store.CloseableResource, AutoCloseable {
        private final Path directory;
        private byte[] stdout = new byte[0];
        private byte[] stderr = new byte[0];
        private byte[] diagnostics = new byte[0];
        private boolean finished;

        private PendingOutput(Path directory) {
            this.directory = directory;
        }

        private void read(boolean required) throws IOException {
            diagnostics = read("sdk-diagnostics.log", required);
            stdout = read("stdout.txt", required);
            stderr = read("stderr.txt", required);
        }

        private byte[] read(String name, boolean required) throws IOException {
            try {
                return Files.readAllBytes(directory.resolve(name));
            } catch (NoSuchFileException failure) {
                if (required) {
                    throw failure;
                }
                return new byte[0];
            }
        }

        private synchronized void finish(boolean success) {
            if (!finished) {
                finished = true;
                System.out.write(stdout, 0, stdout.length);
                System.err.write(stderr, 0, stderr.length);
                if (!success) {
                    System.err.println("Scenario diagnostics: " + directory);
                    System.err.print(new String(diagnostics, StandardCharsets.UTF_8));
                }
                stdout = stderr = diagnostics = new byte[0];
            }
        }

        @Override
        public void close() {
            finish(false);
        }
    }

    /** Child entry point; the marker is never accepted from a system property. */
    public static void main(String[] args) throws Exception {
        childInvocation = args[0];
        var directory = Path.of(args[1]);
        var properties = new Properties();
        properties.load(System.in);
        System.getProperties().putAll(properties);
        var capture = new ChildCapture(directory.resolve("sdk-diagnostics.log"), childInvocation);
        var outcome = new AtomicReference<>("incomplete");
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                capture.close();
                if (!"incomplete".equals(outcome.get())) {
                    var result = new Properties();
                    result.setProperty("invocation", childInvocation);
                    result.setProperty("outcome", outcome.get());
                    var staged = directory.resolve("result.properties.part");
                    try (var output = new FileOutputStream(staged.toFile())) {
                        result.store(output, null);
                        output.getFD().sync();
                    }
                    Files.move(staged, directory.resolve("result.properties"), StandardCopyOption.ATOMIC_MOVE);
                }
            } catch (IOException | RuntimeException failure) {
                failure.printStackTrace(System.err);
            }
        }, "scenario-diagnostic-journal"));
        var verdict = execute(selectUniqueId(childInvocation), childInvocation);
        outcome.set(verdict);
        if ("failed".equals(verdict)) {
            throw new AssertionError("Isolated JUnit scenario failed: " + childInvocation);
        }
    }

    static String execute(DiscoverySelector selector, String expectedInvocation) {
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selector)
                .filters(EngineFilter.includeEngines("junit-jupiter"))
                .configurationParameter("junit.jupiter.execution.parallel.enabled", "false").build();
        var verdict = new Verdict(expectedInvocation);
        try (var session = LauncherFactory.openSession()) {
            session.getLauncher().execute(request, verdict);
        }
        assertFalse(verdict.started.isEmpty(), "The launcher must execute the selected test");
        if (expectedInvocation != null) {
            assertEquals(List.of(expectedInvocation), verdict.started,
                    "The launcher must execute exactly the selected invocation");
        }
        assertEquals(verdict.started, verdict.finished, "Every started invocation must report its final result");
        return verdict.failed ? "failed" : verdict.aborted ? "aborted" : "successful";
    }

    private static final class Verdict implements TestExecutionListener {
        private final String expected;
        private final List<String> started = new ArrayList<>();
        private final List<String> finished = new ArrayList<>();
        private boolean failed;
        private boolean aborted;

        private Verdict(String expected) {
            this.expected = expected;
        }

        @Override
        public void executionStarted(TestIdentifier test) {
            if (test.isTest()) {
                started.add(test.getUniqueId());
            }
        }

        @Override
        public void executionSkipped(TestIdentifier test, String reason) {
            failed = true;
            System.err.println("Selected scenario was skipped: " + test.getUniqueId() + ": " + reason);
        }

        @Override
        public void executionFinished(TestIdentifier test, TestExecutionResult result) {
            if (test.isTest()) {
                finished.add(test.getUniqueId());
            }
            if (result.getStatus() == TestExecutionResult.Status.FAILED) {
                failed = true;
                result.getThrowable().ifPresent(error -> error.printStackTrace(System.err));
            } else if (result.getStatus() == TestExecutionResult.Status.ABORTED) {
                aborted = true;
                result.getThrowable().ifPresent(error -> error.printStackTrace(System.err));
            }
            if (test.isTest() && expected != null && !expected.equals(test.getUniqueId())) {
                failed = true;
            }
        }
    }

    static final class ChildCapture implements AutoCloseable {
        private final FileOutputStream journal;
        private final List<ConsoleFilter> filters = new ArrayList<>();
        private IOException failure;
        private boolean sealed;

        private ChildCapture(Path file, String id) throws IOException {
            this(new FileOutputStream(file.toFile()), id, Logger.getLogger("").getHandlers());
        }

        ChildCapture(FileOutputStream journal, String id, Handler... handlers) throws IOException {
            this.journal = journal;
            journal.write(("Invocation: " + id + "\n").getBytes(StandardCharsets.UTF_8));
            journal.getFD().sync();
            for (var handler : handlers) {
                if (handler instanceof ConsoleHandler) {
                    synchronized (handler) {
                        var filter = new ConsoleFilter(handler, handler.getFilter(), this);
                        filters.add(filter);
                        handler.setFilter(filter);
                    }
                }
            }
        }

        private synchronized boolean retain(LogRecord record) {
            if (sealed || failure != null) {
                return false;
            }
            try {
                record.getSourceClassName();
                var formatted = new StringWriter();
                try (var output = new PrintWriter(formatted)) {
                    output.println(record.getInstant() + " " + record.getSourceClassName() + " "
                            + record.getSourceMethodName() + " [" + record.getLoggerName() + "]");
                    output.println(record.getLevel().getName() + ": " + new SimpleFormatter().formatMessage(record));
                    record.getThrown().printStackTrace(output);
                }
                // Direct writes survive child termination. Forcing the disk here
                // can block the JVM-wide timeout thread that logs this record.
                journal.write(formatted.toString().getBytes(StandardCharsets.UTF_8));
                return true;
            } catch (IOException error) {
                failure = error;
                return false;
            }
        }

        @Override
        public synchronized void close() throws IOException {
            sealed = true;
            try (journal) {
                journal.getFD().sync();
            } catch (IOException error) {
                if (failure == null) {
                    failure = error;
                } else if (failure != error) {
                    failure.addSuppressed(error);
                }
            }
            if (failure != null) {
                throw failure;
            }
            for (var filter : filters) {
                if (filter.handler().getFilter() != filter) {
                    throw new IllegalStateException("Console filter changed during scenario capture");
                }
            }
        }
    }

    private record ConsoleFilter(Handler handler, Filter previous, ChildCapture capture) implements Filter {
        @Override
        public boolean isLoggable(LogRecord record) {
            if (previous != null && !previous.isLoggable(record)) {
                return false;
            }
            if (record.getThrown() == null || record.getLoggerName() == null
                    || !record.getLoggerName().startsWith("com.microsoft.copilot.")) {
                return true;
            }
            return !capture.retain(record);
        }
    }
}
