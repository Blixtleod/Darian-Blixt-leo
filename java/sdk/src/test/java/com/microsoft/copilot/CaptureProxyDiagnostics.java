/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Journals one test invocation's explicitly owned proxy stderr without a new
 * JVM. Accept a {@link ProxyDiagnostics} test parameter and pass it to
 * {@link CapiProxy#CapiProxy(ProxyDiagnostics)}. Unowned proxies and global
 * stdout/stderr are unchanged. Each parameter variant opts in independently.
 *
 * <p>
 * This is a separate policy exception, not expected-exception verification: all
 * stderr from that proxy, including unverified diagnostics, may be quiet on
 * success. Keep the behavioral, shutdown-failure, and cleanup assertions.
 * Journals remain under {@code target/test-exception-logs/proxies/} on success.
 * Setup, body, teardown, or later per-test extension failure/abort replays
 * them. Journal failures fail open and fail the test. Stop every owned proxy
 * and join its diagnostic reader before teardown completes; unfinished captures
 * fail teardown and are cleaned up and replayed.
 *
 * <p>
 * This method-only opt-in neither applies to class lifecycle methods nor
 * propagates to directly called methods or other JVMs. A missing verdict causes
 * class/root cleanup to replay; an abrupt JVM exit cannot replay but retains
 * synced journal bytes. Later class-level failures cannot change an already
 * reported per-test verdict. No diagnostic text or exception type grants
 * ownership.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(ProxyDiagnostics.class)
public @interface CaptureProxyDiagnostics {
}
