/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

// Repository-only example; compile in the generated RPC package to use internal APIs.
package com.microsoft.copilot.generated.rpc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.microsoft.copilot.CopilotClient;
import com.microsoft.copilot.generated.rpc.AgentsParseMarkdownParams;
import com.microsoft.copilot.generated.rpc.AgentsParseMarkdownResultSuccess;
import com.microsoft.copilot.rpc.ClientGitHubOptions;
import com.microsoft.copilot.rpc.CopilotClientMode;
import com.microsoft.copilot.rpc.CopilotClientOptions;
import com.microsoft.copilot.rpc.CreateSessionOptions;
import com.microsoft.copilot.rpc.CustomAgentConfig;
import com.microsoft.copilot.rpc.PermissionHandler;
import com.microsoft.copilot.rpc.ResumeSessionOptions;
import com.microsoft.copilot.rpc.RuntimeConnection;
import com.microsoft.copilot.rpc.SessionAgentOptions;
import com.microsoft.copilot.rpc.SessionPermissionOptions;

class AgentFileAuthoring {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.out.println("Usage: AgentFileAuthoring <runtime-path> <state-directory>");
            return;
        }
        var runtime = Path.of(args[0]);
        // Keep bare executable names on PATH; anchor explicit relative paths before the child changes directories.
        var executable = runtime.isAbsolute() || runtime.getParent() == null
                ? args[0]
                : runtime.toAbsolutePath().toString();
        var state = Files.createDirectories(Path.of(args[1]).toAbsolutePath()).toString();
        try (var client = new CopilotClient(new CopilotClientOptions().setMode(CopilotClientMode.CODING_AGENT)
                .setRuntime(RuntimeConnection.forSpawnedStdio(executable).setBaseDirectory(state).setWorkingDirectory(state))
                .setGitHub(new ClientGitHubOptions().setUseLoggedInUser(false)))) {
            client.start().get();
            var result = client.getRpc().agents.parseMarkdown(AgentsParseMarkdownParams.builder()
                    .markdown("---\nname: policy-agent\ndescription: Tests policy conversion\n"
                            + "model: claude-sonnet-5\nmodel-policy: required\n"
                            + "hooks:\n  postToolUse:\n    - bash: echo finished\n---\nHelp with the task.")
                    .build()).get();
            if (!(result instanceof AgentsParseMarkdownResultSuccess success)) {
                throw new IllegalStateException("The agent Markdown did not parse: " + result);
            }
            var parsed = success.getAgent();
            var definition = new CustomAgentConfig().setName(parsed.name()).setPrompt(parsed.prompt())
                    .setModel(parsed.model())
                    .setModelPolicy(com.microsoft.copilot.generated.AgentModelPolicy.fromValue(parsed.modelPolicy().getValue()))
                    .setHooks(parsed.hooks());
            try (var created = client.createSession(new CreateSessionOptions().setEnableConfigDiscovery(false)
                    .setAgents(new SessionAgentOptions().setDefinitions(List.of(definition)))
                    .setPermissions(new SessionPermissionOptions().setOnRequest(PermissionHandler.APPROVE_ALL))).get()) {
                System.out.println("Created: " + created.getRpc().agent.list().get());
                try (var resumed = client.resumeSession(created.getSessionId(),
                        new ResumeSessionOptions().setEnableConfigDiscovery(false)
                                .setAgents(new SessionAgentOptions().setDefinitions(List.of(definition)))
                                .setPermissions(new SessionPermissionOptions().setOnRequest(PermissionHandler.APPROVE_ALL)))
                        .get()) {
                    System.out.println("Resumed: " + resumed.getRpc().agent.list().get());
                }
            }
        }
    }
}
