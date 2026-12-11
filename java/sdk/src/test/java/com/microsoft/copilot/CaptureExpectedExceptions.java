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
 * Opts a Java SDK test into console capture of explicitly verified exception
 * diagnostics. Apply it to a JUnit Jupiter test class or individual test
 * method. The annotation alone never makes an exception expected, and a passing
 * test does not authorize discarding all of its logs.
 *
 * <h2>Why this exists</h2>
 *
 * <p>
 * Negative tests deliberately provoke failures that the SDK logs while
 * returning a failed future, replying to a callback, or recovering through a
 * compatibility fallback. Printing every such verified failure as a warning and
 * stack trace makes successful test runs look broken and obscures genuine
 * problems. This test-only mechanism quiets the entire verified console record,
 * including its warning header, without changing production logging or test
 * outcomes. Full diagnostics remain in journals, including on success.
 *
 * <h2>Major players</h2>
 *
 * <dl>
 * <dt>{@code CaptureExpectedExceptions}</dt>
 * <dd>A runtime-retained, composed
 * {@link org.junit.jupiter.api.extension.ExtendWith} annotation that registers
 * {@link ExpectedExceptionLogs}. {@link #includeRecords()} additionally enables
 * identity verification of records without throwables.</dd>
 * <dt>{@link ExpectedExceptionLogs}</dt>
 * <dd>The JUnit extension and assertion facade. Its static helpers register
 * actual verified exceptions or synthetic remote-rejection witnesses. A
 * resolved {@code ExpectedExceptionLogs} test parameter is the same facade, not
 * a transferable capture scope.</dd>
 * <dt>{@code ExpectedExceptionLogs.Scope}</dt>
 * <dd>The package-private state for one invocation: its identity, verified
 * exceptions, remote witnesses, durable journal, and final outcome. Each
 * parameterized-test invocation gets its own scope.</dd>
 * <dt>{@code ExpectedExceptionLogs.ConsoleCapture}</dt>
 * <dd>The internal broker installed as a filter on existing root
 * {@link java.util.logging.ConsoleHandler ConsoleHandlers}. It buffers eligible
 * records and coordinates overlapping scopes without treating the currently
 * running test or logging thread as proof of ownership.</dd>
 * <dt>{@link ExpectedExceptionLogs.RemoteFailure}</dt>
 * <dd>A single-use witness for one test-owned fake RPC rejection whose
 * exception identity cannot survive serialization.</dd>
 * <dt>JUnit and the test fixture</dt>
 * <dd>JUnit supplies invocation identity and the final verdict. The fixture
 * owns the failure, protocol replies, threads, and processes, and must assert
 * the actual failure or recovery outcome before claiming its diagnostic.</dd>
 * </dl>
 *
 * <h2>Which output is affected</h2>
 *
 * <p>
 * Capture applies only to records with a
 * {@link java.util.logging.LogRecord#getThrown() Throwable} and a logger name
 * starting with {@code com.microsoft.copilot.}, reaching the root console
 * handlers present when the scope opens. Logger and handler levels, non-console
 * handlers are unchanged. Records without exceptions are unchanged unless
 * {@code includeRecords=true}; then
 * {@link ExpectedExceptionLogs#verifyRecord(java.util.logging.LogRecord, org.junit.jupiter.api.function.Executable)}
 * requires the original record and independent outcome assertions. Each console
 * handler's original filter still decides whether to accept a record; replay
 * does not evaluate that filter a second time.
 *
 * <p>
 * This is not stdout/stderr redirection. Direct console writes, native runtime
 * output, unrelated loggers, and handlers outside those captured root console
 * handlers are not quieted. Class initialization and
 * {@code @BeforeAll}/{@code @AfterAll} are not per-test capture scopes.
 *
 * <h2>Using asserted exceptions</h2>
 *
 * <p>
 * Use
 * {@link ExpectedExceptionLogs#assertThrows(Class, org.junit.jupiter.api.function.Executable)
 * ExpectedExceptionLogs.assertThrows}, rather than JUnit's version, for the
 * failure whose diagnostic should be quiet. It performs the JUnit assertion,
 * returns the actual exception, and registers its identity and cause chain.
 * Continue checking the error code, message, state, and cleanup behavior that
 * distinguish the intended failure from another error.
 *
 * <p>
 * For example, with the usual JUnit and {@code ExecutionException} imports,
 * suppose {@code client} is connected to a fixture that rejects the actual
 * {@code ping} request with JSON-RPC code {@code -32603}:
 *
 * <pre>
 * <code>
 * &#64;CaptureExpectedExceptions
 * &#64;Test
 * void reportsTheRejectedRequest() throws Exception {
 * 	var pending = client.ping("controlled rejection");
 * 	var failure = ExpectedExceptionLogs.assertThrows(ExecutionException.class, pending::get);
 * 	var rpcFailure = assertInstanceOf(JsonRpcException.class, failure.getCause());
 * 	assertEquals(-32603, rpcFailure.getCode());
 * }
 * </code>
 * </pre>
 *
 * <p>
 * If no exception, or the wrong type, is thrown, the assertion fails normally.
 * A different exception with identical text does not match by identity. Every
 * suppressed exception must be independently verified; an expected primary
 * error cannot conceal an unrelated cleanup failure.
 *
 * <h2>Using injected callback or executor failures</h2>
 *
 * <p>
 * When the SDK consumes an injected failure instead of throwing it back to the
 * test, preconstruct that exact {@code Throwable}, make the handler or executor
 * throw it, and call
 * {@link ExpectedExceptionLogs#verify(Throwable, org.junit.jupiter.api.function.Executable)
 * ExpectedExceptionLogs.verify} with assertions proving the handler ran and
 * produced the required result. Verification registers the exception only after
 * those assertions succeed.
 *
 * <p>
 * For a fixture that has triggered {@code handlerFailure} and enqueues the
 * correlated JSON error reply in {@code errorReplies}, the verification is:
 *
 * <pre>{@code
 * ExpectedExceptionLogs.verify(handlerFailure, () -> {
 * 	var reply = errorReplies.take();
 * 	assertEquals(requestId, reply.path("requestId").asText());
 * 	assertEquals(handlerFailure.getMessage(), reply.path("error").asText());
 * });
 * }</pre>
 *
 * <p>
 * Await the actual reply, completed future, or producer termination before
 * verifying. Keep exception registration on the JUnit invocation thread, not
 * inside an arbitrary SDK callback: retain the callback's exception and verify
 * it after joining its public outcome. Merely constructing an exception or
 * registering an expectation does not prove that the failure was exercised or
 * that any record was emitted. See {@link HandlerFailureReplyTest} for working
 * callback fixtures.
 *
 * <h2>Using a synthetic remote-rejection witness</h2>
 *
 * <p>
 * A swallowed compatibility rejection may be recreated as a different exception
 * when its JSON-RPC response is decoded. For a test-owned fake server, use the
 * following protocol instead of matching error text:
 *
 * <ol>
 * <li>On the test invocation thread, create a fresh witness with
 * {@link ExpectedExceptionLogs#remoteFailure(String, int) remoteFailure(method,
 * code)} before starting the operation.</li>
 * <li>When the fake reads the actual request, put the witness's
 * {@link ExpectedExceptionLogs.RemoteFailure#data() data()} in that error
 * response's {@code error.data}. Send through
 * {@link ExpectedExceptionLogs.RemoteFailure#replyTo(Object, String, String, org.junit.jupiter.api.function.Executable)
 * replyTo(connection, id, actualMethod, sender)}, supplying the fake's actual
 * connection identity, request ID, method, and existing response writer. The
 * helper checks non-null connection/ID, the declared method, and single use;
 * the sender must write the correct response ID, error code, and token data.
 * The helper does not encode or send the response itself.</li>
 * <li>Call
 * {@link ExpectedExceptionLogs.RemoteFailure#verify(org.junit.jupiter.api.function.Executable)
 * verify(assertions)} to await and check the public fallback or error outcome
 * and its routing/payload. Its assertion body may initiate the operation.
 * Verification also waits for the recorded successful send.</li>
 * </ol>
 *
 * <p>
 * For example, the test side of a fixture rejecting the first
 * {@code session.sendAndWait} request can use:
 *
 * <pre>{@code
 * var rejection = ExpectedExceptionLogs.remoteFailure("session.sendAndWait", -32601);
 * // Give rejection to the fake, which sends the one witnessed error response.
 * rejection.verify(() -> {
 * 	assertNull(session.sendAndWait(options).get());
 * 	assertEquals(expectedParams, server.takeSendParams());
 * });
 * }</pre>
 *
 * <p>
 * Matching requires the unique token and declared JSON-RPC code, not just a
 * successful test or an unsupported-method message. A token must not be reused
 * for another request. Never modify real runtime responses or add tokens to
 * tests whose contract is the exact error data. See {@link MessageSourceTest}
 * for the complete fake sender and fallback checks.
 *
 * <h2>Observing an SDK-created diagnostic</h2>
 *
 * <p>
 * If no public result exposes an internally created exception, use
 * {@link ExpectedExceptionLogs#verifyInlineDiagnostic(java.util.logging.Logger, Class, org.junit.jupiter.api.function.Executable, java.util.function.Consumer)
 * verifyInlineDiagnostic(logger, type, operation, assertions)} only when the
 * fixture guarantees synchronous logging on the calling thread. For a
 * fixture-owned, unshared producer thread, the corresponding
 * {@link ExpectedExceptionLogs#verifyThreadDiagnostic(java.util.logging.Logger, Thread, Class, org.junit.jupiter.api.function.Executable, java.util.function.Consumer)
 * verifyThreadDiagnostic(logger, thread, type, operation, assertions)} requires
 * the supplied operation to await that producer's actual completion or reply.
 *
 * <p>
 * These helpers require exactly one throwable record received by a handler on
 * the supplied logger, on the specified thread, during the operation.
 * Propagated child-logger records can reach that handler too. They assert the
 * type (following causes), run the supplied failure assertions, and only then
 * register the observed exception. Zero or multiple records, a wrong type, or a
 * failed assertion fails verification. Other threads cannot become expected
 * through this observation. Do not use shared SDK executors, common-pool
 * workers, or timer threads as an ownership witness.
 *
 * <h2>Lifecycle, concurrency, and final verdict</h2>
 *
 * <ol>
 * <li>Before each invocation, the extension opens its scope and journal and
 * joins the console broker. Invocation interceptors bind assertion helpers to
 * the exact JUnit context during test and per-test lifecycle methods, including
 * {@code @Timeout(threadMode = SEPARATE_THREAD)} execution. This binding does
 * not propagate to arbitrary asynchronous work.</li>
 * <li>Before withholding an eligible record, the broker resolves its producer
 * source metadata and writes and syncs the full formatted diagnostic to every
 * open candidate scope's journal. A record may be buffered before its exception
 * is registered. Candidate scopes are not yet proven owners.</li>
 * <li>After each invocation, the extension seals the scope: it stops retaining
 * new records for that scope, syncs/closes its journal, and checks for journal
 * failures or changed console filters. Sealing is not a success verdict.</li>
 * <li>The {@link org.junit.jupiter.api.extension.TestWatcher} uses JUnit's
 * final result, including setup, body, teardown, and later extension failures.
 * For overlapping scopes, a buffered record waits until all its candidate
 * scopes finish. It is quiet only when at least one candidate verifies it and
 * every verifying candidate succeeds. Unmatched records, records with
 * unverified suppressed failures, and records owned by failed or aborted
 * invocations are replayed. An unrelated parallel failure does not claim
 * another test's verified record.</li>
 * <li>When safe, the broker restores the original console filters. Class/root
 * cleanup replays records from scopes that never received a final verdict. A
 * sealed scope cannot claim late producer output.</li>
 * </ol>
 *
 * <p>
 * Capture does not catch test exceptions or convert failures into passes. An
 * unmatched record is made visible, not turned into a new test assertion.
 * Concurrent output can be delayed until candidate verdicts are known, so
 * adjacency to a test's output is not reliable ownership evidence.
 *
 * <h2>Child JVMs and directly invoked methods</h2>
 *
 * <p>
 * A parent annotation cannot configure another JVM. Test-owned entry points in
 * {@code com.microsoft.copilot} can use the package-private
 * {@code ExpectedExceptionLogs.runChild} wrapper:
 *
 * <pre>{@code
 * public static void main(String[] args) throws Exception {
 * 	ExpectedExceptionLogs.runChild(scope -> {
 * 		runOwnedScenario();
 * 	});
 * }
 * }</pre>
 *
 * <p>
 * Here {@code runOwnedScenario} is the child's fixture code: it must perform
 * its setup, assertions, producer joins, and teardown. The wrapper installs a
 * scope and supports the same assertion helpers; it does not run JUnit
 * lifecycle methods. A direct call to an annotated method likewise creates no
 * new JUnit scope. Let child failures escape rather than reporting success, and
 * have the parent check the child's exit and preserve failing output. Pass
 * {@code -Dproject.build.directory=...} explicitly to the child so its journal
 * is retained with the parent's artifacts. Do not filter raw child
 * stdout/stderr. See {@link ForceStopSessionTest} and
 * {@link ExpectedExceptionLogsTest} for executable child examples.
 *
 * <h2>Journals, infrastructure failures, and limits</h2>
 *
 * <p>
 * Each scope creates a UTF-8 journal under
 * {@code ${project.build.directory}/test-exception-logs/<pid>/<uuid>.log},
 * defaulting to {@code target} when the property is absent. Entries include
 * invocation/candidate identities, a sequence, and the full diagnostic.
 * Concurrent candidate journals can contain the same record; that is not proof
 * that every candidate owns it. Java CI uploads this directory separately from
 * Surefire/Failsafe reports, including successful runs.
 *
 * <p>
 * Journals are retained even when a verified console record is quiet. Synced
 * records can survive an abrupt child exit when replay cannot run; recovering
 * them still requires preserving the files. If retaining a record fails, it is
 * allowed through to the console. Journal or configuration faults detected
 * during setup/sealing fail the invocation; faults discovered in final
 * reporting force replay and emit a capture error, since a watcher cannot
 * retroactively change JUnit's verdict.
 *
 * <p>
 * Repair incomplete fake replies, abandoned RPCs, and premature teardown
 * instead of registering their accidental failures as expected. Keep all
 * existing assertions and separately verify suppressed failures. Own each
 * injected exception within its scenario: sharing one exception instance
 * between independent concurrent scenarios makes them indistinguishable by
 * identity. Never claim ownership using class names, message fragments,
 * severity, elapsed time, sleeps, or a passing verdict. Use actual completion
 * rather than a quiet window; existing test timeouts are only hang backstops.
 *
 * <p>
 * Some internally consumed shutdown failures expose neither their exact
 * exception through a public result nor an unshared producer suitable for
 * observation. Such diagnostics must remain visible until a safe ownership
 * witness or fixture repair exists. This annotation is not a fix for genuine
 * runtime failures and is not part of the production SDK API.
 *
 * @see ExpectedExceptionLogs
 * @see ExpectedExceptionLogsTest
 * @see HandlerFailureReplyTest
 * @see MessageSourceTest
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(ExpectedExceptionLogs.class)
public @interface CaptureExpectedExceptions {
    /**
     * Enables buffering of nonthrowable SDK records. Only independently verified
     * original record identities can be quiet on success.
     *
     * @return whether to include nonthrowable records
     */
    boolean includeRecords() default false;
}
