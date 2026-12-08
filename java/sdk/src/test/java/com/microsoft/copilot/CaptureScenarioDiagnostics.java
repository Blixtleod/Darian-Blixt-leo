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
 * Runs one self-contained JUnit invocation in a dedicated JVM and quiets its
 * SDK exception diagnostics only when both the child and the parent invocation
 * succeed. Membership is declared solely by this method annotation; every
 * parameter variant of the method is isolated separately.
 *
 * <p>
 * This is an explicit exception to {@link CaptureExpectedExceptions}, not
 * another way to verify individual failures. Use strict capture by default.
 * Scenario capture is for deliberately exceptional scenarios, such as forced
 * shutdown, whose public behavioral assertions cannot observe every internal
 * exceptional outcome. An unexpected SDK exception in a passing scenario can
 * also be quieted. Do not remove error, routing, cancellation, or cleanup
 * assertions, or use this annotation to make a failing test pass.
 *
 * <h2>Isolation and lifecycle</h2>
 *
 * <p>
 * The child executes the original JUnit unique ID through the standard JUnit
 * Platform launcher and Jupiter engine, including parameter resolution,
 * extensions, setup, assertions, and teardown. Providers must reproduce the
 * same invocations in a fresh JVM. Fixtures must be self-contained: parent
 * instances, static state, and resources cannot be transferred to the child.
 * Parent {@code @BeforeEach}/{@code @AfterEach} methods are skipped; parent
 * class lifecycle and extension callbacks still run normally, outside scenario
 * capture. Their diagnostics remain visible.
 *
 * <p>
 * Fixtures must release and join their owned producers. Capture remains open
 * through child class teardown; its JVM shutdown hook seals the journal.
 * Subsequent logging fails open; sealing does not prove global asynchronous
 * quiescence. The parent waits for actual process exit. A missing verdict,
 * wrong invocation, skipped test, crash, journal failure, or hung child cannot
 * become a passing invocation.
 *
 * <h2>Output and verdict</h2>
 *
 * <p>
 * Only throwable JUL records from {@code com.microsoft.copilot.} accepted by
 * existing root console handlers are captured. Logger levels, original filters,
 * non-console handlers, unrelated records, and raw stdout/stderr are unchanged.
 * Every withheld diagnostic is written and synced before it is quieted.
 * Existing strict exception assertions still execute normally.
 *
 * <p>
 * Journals, unfiltered child stdout/stderr, and the final invocation verdict
 * remain under {@code target/test-exception-logs/scenarios/}, even on success.
 * The parent forwards raw output on every outcome and replays the SDK journal
 * on failure or abort, including a parent invocation teardown failure after
 * child success. An unfinished parent scope also replays at root cleanup. No
 * exception-text matching, time window, thread-name inference, or cross-test
 * ownership claim authorizes suppression.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
@ExtendWith(ScenarioDiagnostics.class)
public @interface CaptureScenarioDiagnostics {
}
