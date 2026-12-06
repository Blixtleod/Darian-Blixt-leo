// Copyright (c) Microsoft Corporation. All rights reserved.

#![cfg(test)]

use copilot_sdk::Client;
use serde_json::{Value, json};

const CATEGORY: &str = "mcp_and_agents";
static E2E: super::support::SharedE2eGroup = super::support::SharedE2eGroup::standard(CATEGORY, 1);

#[tokio::test]
async fn installs_parsed_raw_agent_mcp_on_create_and_resume() {
    super::support::with_shared_e2e_context(
        &E2E,
        CATEGORY,
        "installs_parsed_raw_agent_mcp_on_create_and_resume",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let definition = parse_agent(&client, "create-review-tools", 7).await;
                let created = client
                    .call(
                        "session.create",
                        Some(json!({
                            "workingDirectory": ctx.work_dir(),
                            "enableConfigDiscovery": false,
                            "github": { "fetchManagedSettings": false },
                            "agents": { "definitions": [definition] },
                        })),
                    )
                    .await
                    .expect("create session");
                let session_id = created["sessionId"].as_str().expect("session ID");
                assert_installed_agent(&client, session_id, "create-review-tools", 7).await;

                let definition = parse_agent(&client, "resume-review-tools", 8).await;
                let resumed = client
                    .call(
                        "session.resume",
                        Some(json!({
                            "sessionId": session_id,
                            "enableConfigDiscovery": false,
                            "agents": { "definitions": [definition] },
                        })),
                    )
                    .await
                    .expect("resume session");
                assert_eq!(resumed["sessionId"], session_id);
                assert_installed_agent(&client, session_id, "resume-review-tools", 8).await;
                client
                    .call("session.detach", Some(json!({ "sessionId": session_id })))
                    .await
                    .expect("disconnect resumed session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

async fn parse_agent(client: &Client, command: &str, revision: u32) -> Value {
    // The typed parser and raw configuration helpers are crate-private.
    // This integration test uses the existing raw transport boundary.
    let result = client
        .call("agents.parseMarkdown", Some(json!({
            "markdown": format!(
                "---\nname: raw-reviewer\ndescription: Reviews changes\n\
                 mcp-servers:\n  local: {{ command: {command}, args: [], tools: ['*'], revision: {revision} }}\n\
                 hooks:\n  postToolUse:\n    - bash: echo {revision}\n\
                 ---\nReview the change."
            ),
        })))
        .await
        .expect("parse Markdown");
    assert_eq!(result["kind"], "success", "{result}");
    let mut agent = result["agent"].clone();
    let mut definition = json!({
        "name": agent["name"],
        "prompt": agent["prompt"],
    });
    definition["hooks"] = agent["hooks"].take();
    definition["mcpServers"] = agent["mcpServers"].take();
    definition
}

async fn assert_installed_agent(client: &Client, session_id: &str, command: &str, revision: u32) {
    let result = client
        .call(
            "session.agent.list",
            Some(json!({ "sessionId": session_id })),
        )
        .await
        .expect("list agents");
    let agent = result["agents"]
        .as_array()
        .expect("agent list")
        .iter()
        .find(|agent| agent["name"] == "raw-reviewer")
        .expect("installed custom agent");
    let server = &agent["mcpServers"]["local"];
    assert_eq!(server["command"], json!(command));
    assert_eq!(server["revision"], json!(revision));
    let hooks = &agent["hooks"];
    assert_eq!(
        hooks["postToolUse"][0]["bash"],
        json!(format!("echo {revision}"))
    );
}
