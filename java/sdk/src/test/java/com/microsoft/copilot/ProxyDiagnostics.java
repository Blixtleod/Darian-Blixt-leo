/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ParameterContext;
import org.junit.jupiter.api.extension.ParameterResolver;
import org.junit.jupiter.api.extension.TestWatcher;

/**
 * Invocation-owned proxy stderr capture, resolved only by
 * {@link CaptureProxyDiagnostics}. Parameters carry an explicit owner rather
 * than binding arbitrary worker threads to a test.
 */
public final class ProxyDiagnostics
        implements
            BeforeEachCallback,
            AfterEachCallback,
            AfterAllCallback,
            TestWatcher,
            ParameterResolver {
    private static final ExtensionContext.Namespace NAMESPACE = ExtensionContext.Namespace
            .create(ProxyDiagnostics.class);
    private final Scope scope;

    /** Creates the Jupiter extension, not a transferable capture owner. */
    public ProxyDiagnostics() {
        scope = null;
    }

    private ProxyDiagnostics(Scope scope) {
        this.scope = scope;
    }

    private static Registry registry(ExtensionContext context) {
        return context.getRoot().getStore(NAMESPACE).getOrComputeIfAbsent("registry", ignored -> new Registry(),
                Registry.class);
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        if (!context.getRequiredTestMethod().isAnnotationPresent(CaptureProxyDiagnostics.class)) {
            throw new IllegalStateException("Proxy capture requires a method-only @CaptureProxyDiagnostics opt-in");
        }
        registry(context).add(context.getUniqueId());
    }

    @Override
    public boolean supportsParameter(ParameterContext parameter, ExtensionContext context) {
        return parameter.getParameter().getType() == ProxyDiagnostics.class;
    }

    @Override
    public Object resolveParameter(ParameterContext parameter, ExtensionContext context) {
        return new ProxyDiagnostics(registry(context).get(context.getUniqueId()));
    }

    Capture open(CapiProxy owner) throws IOException {
        if (scope == null) {
            throw new IllegalStateException("Use the ProxyDiagnostics parameter from @CaptureProxyDiagnostics");
        }
        return scope.open(owner);
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        registry(context).get(context.getUniqueId()).seal();
    }

    @Override
    public void testSuccessful(ExtensionContext context) {
        registry(context).finish(context.getUniqueId(), true);
    }

    @Override
    public void testFailed(ExtensionContext context, Throwable cause) {
        registry(context).finish(context.getUniqueId(), false);
    }

    @Override
    public void testAborted(ExtensionContext context, Throwable cause) {
        registry(context).finish(context.getUniqueId(), false);
    }

    @Override
    public void afterAll(ExtensionContext context) {
        registry(context).release(context.getUniqueId());
    }

    private static final class Registry implements ExtensionContext.Store.CloseableResource, AutoCloseable {
        private final Map<String, Scope> scopes = new LinkedHashMap<>();

        synchronized void add(String id) {
            if (scopes.putIfAbsent(id, new Scope(id)) != null) {
                throw new IllegalStateException("Proxy capture already exists: " + id);
            }
        }

        synchronized Scope get(String id) {
            var result = scopes.get(id);
            if (result == null) {
                throw new IllegalStateException("No proxy diagnostic scope: " + id);
            }
            return result;
        }

        void finish(String id, boolean success) {
            Scope result;
            synchronized (this) {
                result = scopes.remove(id);
            }
            if (result != null) {
                result.finish(success);
            }
        }

        void release(String prefix) {
            List<String> ids;
            synchronized (this) {
                ids = scopes.keySet().stream().filter(id -> id.startsWith(prefix)).toList();
            }
            RuntimeException failure = null;
            for (var id : ids) {
                try {
                    finish(id, false);
                } catch (RuntimeException error) {
                    if (failure == null) {
                        failure = error;
                    } else {
                        failure.addSuppressed(error);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void close() {
            release("");
        }
    }

    private static final class Scope {
        private final String id;
        private final List<Capture> captures = new ArrayList<>();
        private boolean sealed;

        Scope(String id) {
            this.id = id;
        }

        synchronized Capture open(CapiProxy owner) throws IOException {
            if (sealed) {
                throw new IllegalStateException("Proxy capture scope already sealed: " + id);
            }
            var directory = Files.createDirectories(Path.of(System.getProperty("project.build.directory", "target"),
                    "test-exception-logs", "proxies", Long.toString(ProcessHandle.current().pid())));
            var file = Files.createTempFile(directory, "stderr-", ".log");
            Files.writeString(Path.of(file + ".invocation"), id);
            var capture = new Capture(owner, file, new FileOutputStream(file.toFile()));
            captures.add(capture);
            return capture;
        }

        synchronized void seal() throws IOException {
            sealed = true;
            IOException failure = null;
            for (var capture : captures) {
                if (!capture.joined || !capture.complete) {
                    failure = append(failure,
                            new IOException("Owned proxy stderr was not joined before teardown: " + capture.file));
                    try {
                        capture.owner.stop(true);
                    } catch (IOException cleanup) {
                        failure = append(failure, cleanup);
                    } catch (InterruptedException cleanup) {
                        Thread.currentThread().interrupt();
                        failure = append(failure, new IOException("Interrupted cleaning up captured proxy", cleanup));
                    } catch (RuntimeException cleanup) {
                        failure = append(failure, new IOException("Cannot clean up captured proxy", cleanup));
                    }
                }
                try {
                    capture.checkJournal();
                } catch (IOException error) {
                    failure = append(failure, error);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }

        void finish(boolean success) {
            try {
                seal();
            } catch (IOException failure) {
                success = false;
                failure.printStackTrace(System.err);
            }
            UncheckedIOException replayFailure = null;
            for (var capture : captures) {
                if (!success) {
                    try {
                        capture.replay();
                    } catch (UncheckedIOException failure) {
                        if (replayFailure == null) {
                            replayFailure = failure;
                        } else {
                            replayFailure.addSuppressed(failure);
                        }
                    }
                }
            }
            if (replayFailure != null) {
                throw replayFailure;
            }
        }
    }

    static IOException append(IOException primary, IOException next) {
        if (primary == null) {
            return next;
        }
        if (primary != next) {
            primary.addSuppressed(next);
        }
        return primary;
    }

    static final class Capture {
        private final CapiProxy owner;
        private final Path file;
        private final FileOutputStream journal;
        private volatile IOException failure;
        private volatile boolean complete;
        volatile boolean joined;
        private boolean replayed;

        Capture(CapiProxy owner, Path file, FileOutputStream journal) {
            this.owner = owner;
            this.file = file;
            this.journal = journal;
        }

        void write(byte[] bytes, int count) {
            if (failure == null) {
                try {
                    journal.write(bytes, 0, count);
                    journal.getFD().sync();
                    return;
                } catch (IOException error) {
                    failure = error;
                    try {
                        replay();
                    } catch (UncheckedIOException replayFailure) {
                        failure = append(failure, replayFailure.getCause());
                    }
                    error.printStackTrace(System.err);
                }
            }
            System.err.write(bytes, 0, count);
            System.err.flush();
        }

        void complete() {
            try (journal) {
                journal.getFD().sync();
            } catch (IOException error) {
                failure = append(failure, error);
            } finally {
                complete = true;
            }
        }

        void checkJournal() throws IOException {
            if (failure != null) {
                throw new IOException("Proxy diagnostic journal failed: " + file, failure);
            }
        }

        synchronized void replay() {
            if (!replayed) {
                try {
                    Files.copy(file, System.err);
                    System.err.flush();
                    replayed = true;
                } catch (IOException error) {
                    throw new UncheckedIOException("Cannot replay proxy diagnostics: " + file, error);
                }
            }
        }
    }
}
