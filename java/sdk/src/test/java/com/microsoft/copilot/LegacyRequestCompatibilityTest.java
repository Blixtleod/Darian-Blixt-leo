/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

package com.microsoft.copilot;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.microsoft.copilot.generated.rpc.AccountLogoutParams;
import com.microsoft.copilot.generated.rpc.CatalogClientContract;
import com.microsoft.copilot.generated.rpc.AuthLoginStepAwaiting;
import com.microsoft.copilot.generated.rpc.AutopilotObjectiveState;
import com.microsoft.copilot.generated.rpc.AutopilotObjectiveStatus;
import com.microsoft.copilot.generated.rpc.AutopilotObjectiveCreditLimit;
import com.microsoft.copilot.generated.rpc.CatalogSearchParams;
import com.microsoft.copilot.generated.rpc.McpPlanInstallParams;
import com.microsoft.copilot.generated.rpc.McpPlanScope;
import com.microsoft.copilot.generated.rpc.ModelSwitchConfirmation;
import com.microsoft.copilot.generated.rpc.RpcCaller;
import com.microsoft.copilot.generated.rpc.ServerRpc;
import com.microsoft.copilot.generated.rpc.SkillsDiscoverParams;
import com.microsoft.copilot.generated.rpc.SkillsDiscoverResult;
import com.microsoft.copilot.generated.rpc.FeatureFlagServiceSnapshot;
import com.microsoft.copilot.generated.rpc.Extension;
import com.microsoft.copilot.generated.rpc.ExtensionSource;
import com.microsoft.copilot.generated.rpc.ExtensionStatus;
import com.microsoft.copilot.generated.rpc.SessionExtensionsListResult;
import com.microsoft.copilot.generated.rpc.SessionExtensionsReconcileResult;
import com.microsoft.copilot.generated.rpc.SessionFeatureFlagsReadParams;
import com.microsoft.copilot.generated.rpc.SessionFeatureFlagsReadResult;
import com.microsoft.copilot.generated.rpc.SessionOpenOptions;
import com.microsoft.copilot.generated.rpc.SessionUpdateAgentOptions;
import com.microsoft.copilot.generated.rpc.SessionAccountsLoginBeginResult;
import com.microsoft.copilot.generated.rpc.SessionOptionsUpdateParams;
import com.microsoft.copilot.generated.rpc.SessionSettingsPatch;
import com.microsoft.copilot.generated.rpc.SessionPermissionsSetRequiredParams;
import com.microsoft.copilot.generated.rpc.SessionRpc;

/**
 * Generated request builders preserve the protocol's wire methods.
 */
class LegacyRequestCompatibilityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void sessionImportPreservesThePublishedConstructorAndArgumentPositions() throws Exception {
        var constructor = com.microsoft.copilot.generated.rpc.SessionsImportParams.class.getConstructor(String.class,
                String.class, String.class, String.class, String.class, Boolean.class, Set.class);
        var request = constructor.newInstance("{}", "/source.jsonl", "/workspace", null, "imported", true,
                Set.of("workingDirectory"));
        assertEquals(MAPPER.readTree("""
                {"jsonl":"{}","inputPath":"/source.jsonl","defaultWorkingDirectory":"/workspace",
                 "workingDirectory":null,"name":"imported","dryRun":true}
                """), MAPPER.valueToTree(request));
    }

    @Test
    void sessionImportExtensibleRequestPreservesClientIdentityAndExplicitNulls() throws Exception {
        var request = new com.microsoft.copilot.generated.rpc.SessionImportRequest("{}", "/source.jsonl", "/workspace")
                .setWorkingDirectory(null).setName("imported").setClientName("sdk-test").setClientKind("sdk")
                .setDryRun(true);
        assertEquals(MAPPER.readTree("""
                {"jsonl":"{}","inputPath":"/source.jsonl","defaultWorkingDirectory":"/workspace",
                 "workingDirectory":null,"name":"imported","clientName":"sdk-test","clientKind":"sdk","dryRun":true}
                """), MAPPER.valueToTree(request));
    }

    @Test
    void objectiveBuilderPreservesWireValues() throws Exception {
        var limit = AutopilotObjectiveCreditLimit.builder().credits(5.0).creditsUsed(0.125)
                .creditsUsedNanoAiu("125000000").build();
        var objective = AutopilotObjectiveState.builder().id(7L).objective("Ship the change")
                .status(AutopilotObjectiveStatus.PAUSED).turnCount(3L).pauseReason("user")
                .completionSummary("Work saved").creditCountNanoAiu("123456789").creditLimit(limit).build();
        assertEquals(MAPPER.readTree("""
                {"id":7,"objective":"Ship the change","status":"paused","turnCount":3,
                 "pauseReason":"user","completionSummary":"Work saved","creditCountNanoAiu":"123456789",
                 "creditLimit":{"credits":5.0,"creditsUsed":0.125,"creditsUsedNanoAiu":"125000000"}}
                """), MAPPER.readTree(MAPPER.writeValueAsBytes(objective)));

        var current = AutopilotObjectiveState.builder().id(7L).objective("Ship the change")
                .status(AutopilotObjectiveStatus.PAUSED).turnCount(3L).pauseReason("user")
                .completionSummary("Work saved").creditCountNanoAiu("123456789").creditLimit(limit)
                .createdAt("2026-01-02T03:04:05Z").resumeCount(2L).build();
        ObjectNode currentWire = MAPPER.valueToTree(objective);
        currentWire.put("createdAt", "2026-01-02T03:04:05Z").put("resumeCount", 2L);
        assertEquals(currentWire, MAPPER.valueToTree(current));
    }

    @Test
    void modelSwitchConfirmationBuilderPreservesWireValues() throws Exception {
        var confirmation = ModelSwitchConfirmation.builder().targetModelDisplayName("GPT-4.1").currentTokens(120000.0)
                .targetLimit(64000.0).longContextLimit(128000.0).build();
        var expected = MAPPER.createObjectNode().put("targetModelDisplayName", "GPT-4.1").put("currentTokens", 120000.0)
                .put("targetLimit", 64000.0).put("longContextLimit", 128000.0);
        assertEquals(expected, MAPPER.valueToTree(confirmation));
        assertNull(confirmation.historyConversionModelDisplayName());

        var current = ModelSwitchConfirmation.builder().targetModelDisplayName("GPT-4.1").currentTokens(120000.0)
                .targetLimit(64000.0).longContextLimit(128000.0).historyConversionModelDisplayName("Claude Sonnet 4.6")
                .build();
        var currentWire = expected.deepCopy().put("historyConversionModelDisplayName", "Claude Sonnet 4.6");
        assertEquals(currentWire, MAPPER.valueToTree(current));
        assertEquals(current, MAPPER.treeToValue(currentWire, ModelSwitchConfirmation.class));
    }

    @Test
    void extensionBuildersPreserveWireValues() throws Exception {
        var extension = Extension.builder().id("user:probe").name("probe").source(ExtensionSource.USER)
                .status(ExtensionStatus.RUNNING).pid(42L).build();
        var expected = MAPPER.createObjectNode().put("id", "user:probe").put("name", "probe").put("source", "user")
                .put("status", "running").put("pid", 42L);
        assertEquals(expected, MAPPER.valueToTree(extension));
        var expectedList = MAPPER.valueToTree(Map.of("extensions", List.of(extension)));
        assertEquals(expectedList,
                MAPPER.valueToTree(SessionExtensionsListResult.builder().extensions(List.of(extension)).build()));
        assertEquals(expectedList,
                MAPPER.valueToTree(SessionExtensionsReconcileResult.builder().extensions(List.of(extension)).build()));

        var current = Extension.builder().id("user:probe").name("probe").source(ExtensionSource.USER)
                .status(ExtensionStatus.RUNNING).pid(42L).modulePath("/extensions/probe.mjs").logPath("/logs/probe.log")
                .build();
        var currentWire = expected.deepCopy();
        currentWire.put("modulePath", "/extensions/probe.mjs");
        currentWire.put("logPath", "/logs/probe.log");
        assertEquals(currentWire, MAPPER.valueToTree(current));
        var currentList = MAPPER
                .valueToTree(Map.of("extensions", List.of(current), "configured", true, "explicitOptOut", false));
        assertEquals(currentList, MAPPER.valueToTree(SessionExtensionsListResult.builder().extensions(List.of(current))
                .configured(true).explicitOptOut(false).build()));
        assertEquals(currentList, MAPPER.valueToTree(SessionExtensionsReconcileResult.builder()
                .extensions(List.of(current)).configured(true).explicitOptOut(false).build()));
    }

    @Test
    void loginBeginAcceptsThePublishedObjectConstructorAndKeepsTypedSteps() throws Exception {
        var wireStep = Map.of("kind", "awaiting");
        var constructor = SessionAccountsLoginBeginResult.class.getConstructor(String.class, Object.class);
        var result = constructor.newInstance("flow", wireStep);
        assertInstanceOf(AuthLoginStepAwaiting.class, result.step());
        assertEquals(MAPPER.valueToTree(Map.of("flowId", "flow", "step", wireStep)), MAPPER.valueToTree(result));

        var typed = AuthLoginStepAwaiting.builder().build();
        assertSame(typed, constructor.newInstance("flow", typed).step());
        assertNull(constructor.newInstance("flow", null).step());
    }

    @Test
    void featureFlagReadBuildersPreserveDefaultWireMode() throws Exception {
        var params = SessionFeatureFlagsReadParams.builder().sessionId("legacy").waitForExpResponse(true)
                .flags(List.of("CONTROLLED")).overrides(List.of()).afterRevision(4L).build();
        assertEquals(
                MAPPER.valueToTree(Map.of("sessionId", "legacy", "waitForExpResponse", true, "flags",
                        List.of("CONTROLLED"), "overrides", List.of(), "afterRevision", 4L)),
                MAPPER.valueToTree(params));

        var snapshot = MAPPER.readValue("""
                {"serviceId":"local","revision":1,"active":true,"expResponseResolved":true,"flags":{"CONTROLLED":false},
                 "expFlags":{},"response":{},"autoApprovalTargeted":false,
                 "reasoningSummariesArm":{"offByDefault":false,"hintEnabled":false},
                 "gptDefaultModelEnabled":false}
                """, FeatureFlagServiceSnapshot.class);
        var result = SessionFeatureFlagsReadResult.builder().snapshot(snapshot).flags(Map.of("CONTROLLED", false))
                .overrides(List.of(false)).build();
        assertEquals(MAPPER.valueToTree(
                Map.of("snapshot", snapshot, "flags", Map.of("CONTROLLED", false), "overrides", List.of(false))),
                MAPPER.valueToTree(result));
    }

    @Test
    void permissionRequiredBuilderOmitsProviderIdentity() throws Exception {
        var params = SessionPermissionsSetRequiredParams.builder().sessionId("legacy").required(true).build();
        assertEquals("legacy", params.sessionId());
        assertTrue(params.required());
        assertNull(params.providerId());
        assertEquals(MAPPER.valueToTree(Map.of("sessionId", "legacy", "required", true)), MAPPER.valueToTree(params));
    }

    @Test
    void permissionProviderUsesTheSameMethodAndPreservesBothBooleanValues() {
        var caller = new RecordingCaller();
        var session = new SessionRpc(caller, "permission-session");
        for (boolean required : new boolean[]{false, true}) {
            session.permissions.setRequired(SessionPermissionsSetRequiredParams.builder()
                    .sessionId("permission-session").required(required).providerId("provider").build());
            var call = caller.calls.get(caller.calls.size() - 1);
            assertEquals("session.permissions.setRequired", call.method());
            assertEquals(
                    MAPPER.valueToTree(
                            Map.of("sessionId", "permission-session", "required", required, "providerId", "provider")),
                    call.params());
        }
    }

    private static final class RecordingCaller implements RpcCaller {
        record Call(String method, JsonNode params) {
        }

        final List<Call> calls = new ArrayList<>();

        @Override
        public <T> CompletableFuture<T> invoke(String method, Object params, Class<T> resultType) {
            calls.add(new Call(method, MAPPER.valueToTree(params)));
            return CompletableFuture.completedFuture(null);
        }
    }

    @Test
    void skillDiscoveryPreservesNullCallsAndForwardsTheRichRequest() {
        var caller = new RecordingCaller();
        var skills = new ServerRpc(caller).skills;
        skills.discover(null).join();
        Function<SkillsDiscoverParams, CompletableFuture<SkillsDiscoverResult>> legacy = skills::discover;
        legacy.apply(
                SkillsDiscoverParams.builder().projectPaths(List.of("project")).skillDirectories(List.of("explicit"))
                        .ignoredSkillsLocations(List.of("ignored")).excludeHostSkills(false).build())
                .join();
        skills.discover(SkillsDiscoverParams.builder().projectPaths(List.of("project")).configDir("scoped")
                .excludeHostSkills(false).blockUserAndWorkspaceSkills(true).build()).join();

        assertEquals(3, caller.calls.size());
        for (var call : caller.calls) {
            assertEquals("skills.discover", call.method());
        }
        assertTrue(caller.calls.get(0).params().isNull());
        assertEquals(
                MAPPER.valueToTree(Map.of("projectPaths", List.of("project"), "skillDirectories", List.of("explicit"),
                        "ignoredSkillsLocations", List.of("ignored"), "excludeHostSkills", false)),
                caller.calls.get(1).params());
        assertEquals(
                MAPPER.valueToTree(Map.of("projectPaths", List.of("project"), "configDir", "scoped",
                        "excludeHostSkills", false, "blockUserAndWorkspaceSkills", true)),
                caller.calls.get(2).params());
    }

    private static CatalogClientContract contract() {
        return CatalogClientContract.builder().protocolVersion(3L).requiredCapabilities(List.of("mcp-install-planning"))
                .build();
    }

    private static Map<String, String> candidate() {
        return Map.of("kind", "candidate", "candidateHandle", "candidate", "searchId", "search");
    }

    @Test
    void sessionOptionsBuilderOmitsFeatureFlagConfiguration() {
        var options = SessionOpenOptions.builder().sessionId("session").build();

        assertEquals("session", options.sessionId());
        assertNull(options.experiments());
        assertFalse(MAPPER.valueToTree(options).has("experiments"));
    }

    @Test
    void sessionOptionsCanonicalConstructorPreservesExplicitNullPresence() throws ReflectiveOperationException {
        assertCanonicalPresence(com.microsoft.copilot.generated.rpc.SessionOpenExperimentOptions.class, "assignments",
                "configuration");
    }

    @Test
    void sessionUpdatesCanonicalConstructorPreservesExplicitNullPresence() throws ReflectiveOperationException {
        assertCanonicalPresence(SessionUpdateAgentOptions.class, "includedBuiltinAgents", "directories");
    }

    @Test
    void sessionUpdatesChangeSettingsWithoutChangingDiscovery() {
        for (boolean explicitNull : new boolean[]{true, false}) {
            var agents = SessionUpdateAgentOptions.builder();
            if (explicitNull) {
                agents.includedBuiltinAgents(null);
            }
            var group = agents.build();
            var value = SessionOptionsUpdateParams.builder().sessionId("session")
                    .settings(SessionSettingsPatch.builder().memory(false).build()).agents(group).build();
            var expected = MAPPER.createObjectNode().put("sessionId", "session");
            expected.set("settings", MAPPER.valueToTree(Map.of("memory", false)));
            var expectedAgents = expected.putObject("agents");
            if (explicitNull) {
                expectedAgents.putNull("includedBuiltinAgents");
            }
            assertEquals(expected, MAPPER.valueToTree(value));
            assertEquals(explicitNull ? Set.of("includedBuiltinAgents") : Set.of(), group.$explicitNulls());
        }
    }

    private static void assertCanonicalPresence(Class<?> type, String nullableField, String addedField)
            throws ReflectiveOperationException {
        var components = type.getRecordComponents();
        var canonicalConstructor = type.getConstructor(
                Arrays.stream(components).map(component -> component.getType()).toArray(Class<?>[]::new));
        int presenceIndex = Arrays.stream(components).map(component -> component.getName()).toList()
                .indexOf("$explicitNulls");
        assertTrue(presenceIndex >= 0);
        var arguments = new Object[components.length];
        int sessionIdIndex = Arrays.stream(components).map(component -> component.getName()).toList()
                .indexOf("sessionId");
        if (sessionIdIndex >= 0) {
            arguments[sessionIdIndex] = "session";
        }

        for (Set<String> explicitNulls : Arrays.<Set<String>>asList(new HashSet<>(Set.of(nullableField)), null)) {
            arguments[presenceIndex] = explicitNulls;
            var value = canonicalConstructor.newInstance(arguments);
            assertEquals(explicitNulls == null ? Set.of() : Set.of(nullableField),
                    type.getMethod("$explicitNulls").invoke(value));
            var wire = MAPPER.valueToTree(value);
            assertFalse(wire.has(addedField));
            if (explicitNulls == null) {
                assertFalse(wire.has(nullableField));
            } else {
                assertEquals(Set.of(nullableField), explicitNulls);
                assertTrue(wire.has(nullableField));
                assertTrue(wire.get(nullableField).isNull());
            }
        }
    }

    @Test
    void accountLogoutRoutesTargetedRemovalAndSessionSignOutSeparately() {
        var caller = new RecordingCaller();
        var server = new ServerRpc(caller);
        var wire = Map.of("accountId", "account");
        for (Object value : List.<Object>of(wire, MAPPER.valueToTree(wire))) {
            server.account.logout(MAPPER.convertValue(value, AccountLogoutParams.class)).join();
        }
        server.account.logout(AccountLogoutParams.builder().accountId("account").build()).join();
        new SessionRpc(caller, "session").accounts.logout().join();

        var remove = new RecordingCaller.Call("account.logout", MAPPER.valueToTree(wire));
        var signOut = new RecordingCaller.Call("session.accounts.logout",
                MAPPER.valueToTree(Map.of("sessionId", "session")));
        assertEquals(List.of(remove, remove, remove, signOut), caller.calls);
    }

    @Test
    void existingRecordCallsOmitTheAddedFields() {
        var caller = new RecordingCaller();
        var server = new ServerRpc(caller);

        server.mcp.planInstall(McpPlanInstallParams.builder().contract(contract()).source(candidate())
                .scope(McpPlanScope.USER).build());
        server.catalog
                .search(CatalogSearchParams.builder().contract(contract()).query("catalogue query").limit(4L).build());

        assertEquals(2, caller.calls.size());
        var plan = caller.calls.get(0);
        assertEquals("mcp.planInstall", plan.method());
        assertEquals("user", plan.params().path("scope").asText());
        assertFalse(plan.params().has("policySessionId"));
        var search = caller.calls.get(1);
        assertEquals("catalog.search", search.method());
        assertEquals(4, search.params().path("limit").asInt());
        assertFalse(search.params().has("policySessionId"));
    }

    @Test
    void requestBuildersUseTheSameWireMethodWithFlatParams() {
        var caller = new RecordingCaller();
        var server = new ServerRpc(caller);

        server.mcp.planInstall(McpPlanInstallParams.builder().contract(contract()).source(candidate())
                .scope(McpPlanScope.USER).policySessionId("s").build());
        server.catalog.search(CatalogSearchParams.builder().contract(contract()).query("catalogue query")
                .policySessionId("s").build());

        var plan = caller.calls.get(0);
        assertEquals("mcp.planInstall", plan.method());
        assertEquals(MAPPER.valueToTree(Map.of("contract",
                Map.of("protocolVersion", 3L, "requiredCapabilities", List.of("mcp-install-planning")), "source",
                candidate(), "scope", "user", "policySessionId", "s")), plan.params());
        var search = caller.calls.get(1);
        assertEquals("catalog.search", search.method());
        assertEquals("catalogue query", search.params().path("query").asText());
        assertEquals("s", search.params().path("policySessionId").asText());
        assertFalse(search.params().has("limit"));
    }

    @Test
    void requestBuildersRequireTheirMandatoryInputs() {
        assertThrows(IllegalStateException.class, () -> McpPlanInstallParams.builder().source(candidate()).build());
        assertThrows(IllegalStateException.class, () -> McpPlanInstallParams.builder().contract(contract()).build());
        assertThrows(IllegalStateException.class, () -> CatalogSearchParams.builder().contract(contract()).build());
    }
}
