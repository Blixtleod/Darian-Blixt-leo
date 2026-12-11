//! Real-boundary coverage for hostless extension discovery and lifecycle.
//!
//! Router tests can prove provider dispatch without exercising runtime session
//! setup, while an empty extension-list smoke test never requires the runtime
//! to install extension services. This test requires both boundaries and is
//! ignored until a real wrapper/runtime.node pair is supplied explicitly.

#![cfg(unix)]
#![allow(clippy::unwrap_used)]

#[cfg(feature = "in-process")]
use copilot_sdk::InProcessRuntimeOptions;
use copilot_sdk::{OwnedRuntimeOptions, RuntimeConnection, SpawnedProcessOptions};
use std::collections::HashMap;
#[cfg(feature = "in-process")]
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use copilot_sdk::extension_launch_provider::{
    ExtensionLaunchProfile, ExtensionLaunchProvider, ExtensionLaunchProviderResolveRequest,
    ExtensionLaunchProviderResolveResult,
};
use copilot_sdk::handler::ApproveAllHandler;
use copilot_sdk::rpc::{
    ExtensionSource, ExtensionStatus, ExtensionsDisableRequest, ExtensionsEnableRequest,
    ToolResult, ToolResultType, ToolsExecuteRequest,
};
use copilot_sdk::{CliProgram, Client, ClientOptions, CreateSessionOptions};
use serde_json::{Value, json};
use tokio::sync::{Semaphore, mpsc};
use tokio::time::{sleep, timeout};

const TEST_TIMEOUT: Duration = Duration::from_secs(15);
const RUNTIME_PATH_ENV: &str = "COPILOT_RUNTIME_E2E_PATH";

struct RecordingProvider {
    executable: PathBuf,
    state_path: PathBuf,
    requests: mpsc::UnboundedSender<ExtensionLaunchProviderResolveRequest>,
    first_launch_gate: Option<(Arc<AtomicBool>, Arc<Semaphore>)>,
}

#[async_trait]
impl ExtensionLaunchProvider for RecordingProvider {
    async fn resolve(
        &self,
        request: ExtensionLaunchProviderResolveRequest,
    ) -> copilot_sdk::Result<ExtensionLaunchProviderResolveResult> {
        self.requests.send(request.clone()).unwrap();
        if let Some((first, gate)) = &self.first_launch_gate
            && first.swap(false, Ordering::AcqRel)
        {
            gate.acquire().await.unwrap().forget();
        }
        Ok(ExtensionLaunchProviderResolveResult {
            launch: Some(ExtensionLaunchProfile {
                executable: self.executable.to_string_lossy().into_owned(),
                args: Vec::new(),
                env: HashMap::from([
                    ("EXTENSION_PATH".to_string(), request.module_path.clone()),
                    (
                        "FIXTURE_STATE_PATH".to_string(),
                        self.state_path.to_string_lossy().into_owned(),
                    ),
                    ("COPILOT_AUTO_UPDATE".to_string(), "false".to_string()),
                    (
                        "COPILOT_SDK_PATH".to_string(),
                        "provider-must-not-win".to_string(),
                    ),
                    (
                        "SESSION_ID".to_string(),
                        "provider-must-not-win".to_string(),
                    ),
                    (
                        "COPILOT_EXTENSION_PARENT_PID".to_string(),
                        "provider-must-not-win".to_string(),
                    ),
                ]),
            }),
        })
    }
}

#[tokio::test(flavor = "multi_thread")]
#[ignore = "requires COPILOT_RUNTIME_E2E_PATH to name a real wrapper/runtime.node pair"]
async fn real_wrapper_installs_and_runs_hostless_extensions() {
    let runtime_path = std::env::var_os(RUNTIME_PATH_ENV)
        .map(PathBuf::from)
        .expect("COPILOT_RUNTIME_E2E_PATH must name a copilot-runtime executable");
    assert_runtime_pair(&runtime_path);

    let home = tempfile::tempdir().unwrap();
    let workspace = tempfile::tempdir().unwrap();
    let extension_dir = workspace
        .path()
        .join(".github")
        .join("extensions")
        .join("lifecycle");
    std::fs::create_dir_all(&extension_dir).unwrap();
    let module_path = extension_dir.join("extension.mjs");
    std::fs::write(&module_path, "export default {};\n").unwrap();
    let module_path = std::fs::canonicalize(module_path).unwrap();
    let sdk_path = home.path().join("extension-sdk");
    std::fs::create_dir_all(&sdk_path).unwrap();
    // The Rust child needs no JS modules, but the SDK override validates their presence.
    for module in ["index.js", "extension.js"] {
        std::fs::write(sdk_path.join(module), "").unwrap();
    }
    let sdk_path = std::fs::canonicalize(sdk_path).unwrap();
    let state_path = home.path().join("extension-state.jsonl");
    let (request_tx, mut request_rx) = mpsc::unbounded_channel();

    let options = ClientOptions::new(copilot_sdk::ClientMode::CodingAgent)
        .with_runtime(RuntimeConnection::for_spawned_stdio(
            SpawnedProcessOptions::new()
                .with_program(CliProgram::Path(runtime_path))
                .with_working_directory(workspace.path())
                .with_env_remove(["COPILOT_CLI_DIST_DIR"])
                .with_owned(|_| OwnedRuntimeOptions::new().with_base_directory(home.path())),
        ))
        .with_github(|group| group.with_use_logged_in_user(false))
        .with_extensions(|group| {
            group.with_launch_provider(RecordingProvider {
                executable: PathBuf::from(env!("CARGO_BIN_EXE_copilot-extension-test-fixture"))
                    .canonicalize()
                    .unwrap(),
                state_path: state_path.clone(),
                requests: request_tx,
                first_launch_gate: None,
            })
        });
    let client = Client::start(options).await.unwrap();
    let session = client
        .create_session(
            CreateSessionOptions::default()
                .with_extensions(|group| group.with_enabled(true))
                .with_extensions(|group| group.with_sdk_path(sdk_path.to_string_lossy()))
                .with_permissions(|group| group.with_on_request(Arc::new(ApproveAllHandler))),
        )
        .await
        .unwrap();

    let first_request = recv_request(&mut request_rx).await;
    assert_request(&first_request, &module_path);
    let first_start = wait_for_starts(&state_path, 1).await.remove(0);
    assert_runtime_owned_environment(&first_start, session.id(), &sdk_path, &module_path);
    let first_pid = json_pid(&first_start);
    let wrapper_pid = json_parent_pid(&first_start);
    assert_eq!(direct_child_pids(wrapper_pid), vec![first_pid]);

    let listed = session.rpc().extensions().list().await.unwrap();
    assert_eq!(listed.extensions.len(), 1);
    assert_eq!(listed.extensions[0].id, "project:lifecycle");

    let result = session
        .rpc()
        .tools()
        .execute(ToolsExecuteRequest {
            arguments: json!({ "text": "sdk-boundary" }),
            name: "fixture_echo".to_string(),
            tool_call_id: Some("fixture-call".to_string()),
        })
        .await
        .unwrap();
    match result {
        ToolResult::String(value) => assert_eq!(value, "echoed"),
        ToolResult::ToolResultExpanded(result) => {
            assert_eq!(result.text_result_for_llm, "echoed");
            assert_eq!(result.result_type, ToolResultType::Success);
        }
    }
    wait_for_invocations(&state_path, 1).await;

    session
        .rpc()
        .extensions()
        .disable(ExtensionsDisableRequest {
            id: "project:lifecycle".to_string(),
        })
        .await
        .unwrap();
    wait_for_process_exit(first_pid).await;
    let disabled = session.rpc().extensions().list().await.unwrap();
    assert_eq!(disabled.extensions[0].status, ExtensionStatus::Disabled);

    session
        .rpc()
        .extensions()
        .enable(ExtensionsEnableRequest {
            id: "project:lifecycle".to_string(),
        })
        .await
        .unwrap();
    let second_request = recv_request(&mut request_rx).await;
    assert_request(&second_request, &module_path);
    let starts = wait_for_starts(&state_path, 2).await;
    let second_pid = json_pid(&starts[1]);
    assert_ne!(second_pid, first_pid);
    assert!(process_exists(second_pid));
    assert_eq!(json_parent_pid(&starts[1]), wrapper_pid);
    assert_eq!(direct_child_pids(wrapper_pid), vec![second_pid]);
    let enabled = session.rpc().extensions().list().await.unwrap();
    assert_eq!(enabled.extensions[0].status, ExtensionStatus::Running);

    client.stop().await.unwrap();
    wait_for_process_exit(second_pid).await;
    wait_for_process_exit(wrapper_pid).await;
    assert!(request_rx.try_recv().is_err());
}

#[tokio::test(flavor = "multi_thread")]
#[cfg(feature = "in-process")]
#[ignore = "requires COPILOT_RUNTIME_E2E_PATH to name a real wrapper/runtime.node pair"]
async fn accepted_extension_reload_survives_same_owner_host_reconstruction() {
    let runtime_path = std::env::var_os(RUNTIME_PATH_ENV)
        .map(PathBuf::from)
        .expect("COPILOT_RUNTIME_E2E_PATH must name a copilot-runtime executable");
    assert_runtime_pair(&runtime_path);
    assert_eq!(
        PathBuf::from(std::env::var_os("COPILOT_CLI_PATH").expect("COPILOT_CLI_PATH"))
            .canonicalize()
            .unwrap(),
        runtime_path.canonicalize().unwrap(),
        "The in-process SDK must load the selected same-checkout runtime"
    );
    let home = tempfile::tempdir().unwrap();
    let workspace = tempfile::tempdir().unwrap();
    let sdk_path = home.path().join("extension-sdk");
    std::fs::create_dir_all(&sdk_path).unwrap();
    let state_path = home.path().join("reconstructed-extension.jsonl");
    let (request_tx, mut request_rx) = mpsc::unbounded_channel();
    let gate = Arc::new(Semaphore::new(0));
    struct ReleaseGate(Arc<Semaphore>);
    impl Drop for ReleaseGate {
        fn drop(&mut self) {
            self.0.add_permits(1);
        }
    }
    let release = ReleaseGate(Arc::clone(&gate));
    let client = Client::start(
        ClientOptions::new(copilot_sdk::ClientMode::CodingAgent)
            .with_runtime(RuntimeConnection::for_in_process(
                InProcessRuntimeOptions::new()
                    .with_owned(|_| OwnedRuntimeOptions::new().with_base_directory(home.path())),
            ))
            .with_github(|group| group.with_use_logged_in_user(false))
            .with_extensions(|group| {
                group.with_launch_provider(RecordingProvider {
                    executable: PathBuf::from(env!("CARGO_BIN_EXE_copilot-extension-test-fixture"))
                        .canonicalize()
                        .unwrap(),
                    state_path: state_path.clone(),
                    requests: request_tx,
                    first_launch_gate: Some((Arc::new(AtomicBool::new(true)), Arc::clone(&gate))),
                })
            }),
    )
    .await
    .unwrap();
    client
        .call(
            "host.configureSessionDefaults",
            Some(json!({
                "featureFlags": {"EXTENSIONS": true},
                "bundledExtensionSdkPath": sdk_path,
            })),
        )
        .await
        .unwrap();
    let id = uuid::Uuid::new_v4().to_string();
    let payload = json!({
        "sessionId": id,
        "isLocalSession": true,
        "sessionFsIsLocal": true,
        "processWorkingDirectory": workspace.path(),
        "sessionStatePath": home.path().join("session-state").join(&id),
        "workingDirectoryConventions": "posix",
        "defaultIntegrationId": "extension-reconstruction-test",
        "creationOrigin": "intentional_fresh",
        "updateOptionsJson": json!({"options": {}}).to_string(),
        "options": {
            "configDirectory": home.path(),
            "workingDirectory": workspace.path(),
            "enableConfigDiscovery": false,
            "lifecycleDiagnostics": {"expose": true},
        },
    })
    .to_string();
    client.create_host_session(&payload).await.unwrap();
    client
        .call(
            "session.permissions.configure",
            Some(json!({
                "sessionId": id,
                "rules": {
                    "approved": [{"kind": "extension-launch", "argument": "project:lifecycle"}],
                    "denied": [],
                },
            })),
        )
        .await
        .unwrap();
    client
        .call(
            "session.extensions.configure",
            Some(json!({
                "sessionId": id,
                "homeDirectory": home.path(),
                "projectRoot": workspace.path(),
                "workingDirectory": workspace.path(),
                "sdkPath": sdk_path,
                "includeSources": ["project"],
                "disabledIds": [],
                "disabledIdsFromSettings": true,
                "blockedEnv": [],
                "launchProcesses": true,
                "retainProcessesIfUnchanged": true,
                "managementToolsEnabled": false,
                "exposeManagementTools": true,
                "settingsPath": home.path().join("settings.json"),
            })),
        )
        .await
        .unwrap();
    client
        .call(
            "session.extensions.reconcile",
            Some(json!({"sessionId": id, "hostReadiness": {"trusted": true, "permissionsReady": true}})),
        )
        .await
        .unwrap();
    client
        .call(
            "session.extensions.reload",
            Some(json!({"sessionId": id, "hostOptions": {"globalConfigUnchanged": true}})),
        )
        .await
        .unwrap();
    let extension_dir = workspace.path().join(".github/extensions/lifecycle");
    std::fs::create_dir_all(&extension_dir).unwrap();
    std::fs::write(extension_dir.join("extension.mjs"), "export default {};\n").unwrap();
    let reload_client = client.clone();
    let reload_id = id.clone();
    let mut reloading = tokio::spawn(async move {
        reload_client
            .call(
                "session.extensions.reload",
                Some(
                    json!({"sessionId": reload_id, "hostOptions": {"globalConfigUnchanged": true}}),
                ),
            )
            .await
    });
    tokio::select! {
        request = request_rx.recv() => {
            assert!(request.is_some(), "The launch provider closed before the reload");
        }
        result = &mut reloading => {
            let state = client
                .call("session.extensions.getHostState", Some(json!({"sessionId": id})))
                .await
                .unwrap();
            let inventory = client
                .call("session.extensions.inspectService", Some(json!({"sessionId": id})))
                .await;
            panic!("The reload ended before its launch callback: {result:?}; state={state}; inventory={inventory:?}");
        }
    }
    let pending = client
        .call(
            "session.extensions.getHostState",
            Some(json!({"sessionId": id})),
        )
        .await
        .unwrap();
    assert_eq!(pending["reconciliation"]["pending"], true, "{pending}");

    let mut lifecycle_cursor = None;
    let mut before_reconstruction = Vec::new();
    drain_extension_lifecycle(
        &client,
        &id,
        &mut lifecycle_cursor,
        &mut before_reconstruction,
    )
    .await;
    let previous_incarnations: HashSet<_> = before_reconstruction
        .iter()
        .filter_map(|event| event["data"]["incarnationId"].as_str().map(str::to_owned))
        .collect();
    assert_eq!(previous_incarnations.len(), 1, "{before_reconstruction:?}");
    let mut reconstruction_events = Vec::new();
    client.create_host_session(&payload).await.unwrap();
    // Each incarnation owns a separate diagnostics cursor and retained buffer.
    lifecycle_cursor = None;
    let (successor_identity, _) = timeout(TEST_TIMEOUT, async {
        loop {
            drain_extension_lifecycle(
                &client,
                &id,
                &mut lifecycle_cursor,
                &mut reconstruction_events,
            )
            .await;
            let reserved =
                replacement_configure_operations(&reconstruction_events, &previous_incarnations);
            assert!(reserved.len() <= 1, "{reconstruction_events:?}");
            if reserved.len() == 1 {
                break reserved.into_iter().next().unwrap();
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap_or_else(|_| {
        panic!(
            "The reconstruction did not reserve a configure operation: {reconstruction_events:?}"
        )
    });
    let waiting_revisions: HashSet<_> = reconstruction_events
        .iter()
        .filter_map(|event| {
            let data = &event["data"];
            let operation = &data["changedOperation"];
            (data["system"] == "extensions"
                && data["incarnationId"].as_str() == Some(successor_identity.0.as_str())
                && operation["operationId"].as_str() == Some(successor_identity.1.as_str())
                && operation["trigger"] == "configure"
                && operation["step"] == "awaiting-lifecycle-lock"
                && operation.get("disposition").is_none())
            .then(|| operation["operationRevision"].as_i64().unwrap())
        })
        .collect();
    assert!(!waiting_revisions.is_empty(), "{reconstruction_events:?}");
    drop(release);
    reloading.await.unwrap().unwrap();
    timeout(TEST_TIMEOUT, async {
        loop {
            drain_extension_lifecycle(
                &client,
                &id,
                &mut lifecycle_cursor,
                &mut reconstruction_events,
            )
            .await;
            let operations =
                replacement_configure_operations(&reconstruction_events, &previous_incarnations);
            assert_eq!(operations.len(), 1, "{reconstruction_events:?}");
            let successor = &operations[&successor_identity];
            if let Some(disposition) = successor["disposition"].as_str() {
                assert_eq!(disposition, "succeeded", "{successor}");
                assert!(
                    waiting_revisions.iter().all(|waiting_revision| {
                        successor["operationRevision"].as_i64().unwrap() > *waiting_revision
                    }),
                    "{successor}"
                );
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap_or_else(|_| {
        panic!("The reserved configure operation did not settle: {reconstruction_events:?}")
    });
    loop {
        let state = client
            .call(
                "session.extensions.getHostState",
                Some(json!({"sessionId": id})),
            )
            .await
            .unwrap();
        if state["reconciliation"]["pending"] == false {
            assert_eq!(state["reconciliation"]["runningCount"], 1, "{state}");
            break;
        }
        tokio::task::yield_now().await;
    }
    let inventory = client
        .call("session.extensions.list", Some(json!({"sessionId": id})))
        .await
        .unwrap();
    assert_eq!(inventory["extensions"][0]["id"], "project:lifecycle");
    assert_eq!(inventory["extensions"][0]["status"], "running");
    client.stop().await.unwrap();
}

#[cfg(feature = "in-process")]
async fn drain_extension_lifecycle(
    client: &Client,
    session_id: &str,
    cursor: &mut Option<Value>,
    events: &mut Vec<Value>,
) {
    loop {
        let mut request = json!({"sessionId": session_id, "max": 500});
        if let Some(cursor) = cursor.as_ref() {
            request["cursor"] = cursor.clone();
        }
        let page = client
            .call("session.diagnostics.lifecycle.read", Some(request))
            .await
            .unwrap();
        assert_eq!(page["cursorStatus"], "ok", "{page}");
        events.extend(page["events"].as_array().unwrap().iter().cloned());
        *cursor = Some(page["cursor"].clone());
        if page["hasMore"] == false {
            break;
        }
    }
}

#[cfg(feature = "in-process")]
fn replacement_configure_operations(
    events: &[Value],
    previous_incarnations: &HashSet<String>,
) -> HashMap<(String, String), Value> {
    let mut operations = HashMap::new();
    for event in events {
        let data = &event["data"];
        let operation = &data["changedOperation"];
        if data["system"] != "extensions" || operation["trigger"] != "configure" {
            continue;
        }
        let incarnation = data["incarnationId"].as_str().unwrap();
        if previous_incarnations.contains(incarnation) {
            continue;
        }
        let operation_id = operation["operationId"].as_str().unwrap();
        operations.insert(
            (incarnation.to_owned(), operation_id.to_owned()),
            operation.clone(),
        );
    }
    operations
}

fn assert_runtime_pair(runtime_path: &Path) {
    assert!(runtime_path.is_file(), "missing {}", runtime_path.display());
    let runtime_node = runtime_path.parent().unwrap().join("runtime.node");
    assert!(runtime_node.is_file(), "missing {}", runtime_node.display());
}

async fn recv_request(
    requests: &mut mpsc::UnboundedReceiver<ExtensionLaunchProviderResolveRequest>,
) -> ExtensionLaunchProviderResolveRequest {
    timeout(TEST_TIMEOUT, requests.recv())
        .await
        .expect(
            "runtime never invoked extensionLaunchProvider.resolve; hostless extension services \
             may not be installed",
        )
        .expect("provider request channel closed")
}

fn assert_request(request: &ExtensionLaunchProviderResolveRequest, module_path: &Path) {
    assert_eq!(request.id, "project:lifecycle");
    assert_eq!(request.name, "lifecycle");
    assert_eq!(request.source, ExtensionSource::Project);
    assert_eq!(Path::new(&request.module_path), module_path);
}

fn read_state(path: &Path) -> Vec<Value> {
    let Ok(contents) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    contents
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect()
}

async fn wait_for_starts(path: &Path, count: usize) -> Vec<Value> {
    wait_for_state(path, "start", count).await
}

async fn wait_for_invocations(path: &Path, count: usize) -> Vec<Value> {
    wait_for_state(path, "invoke", count).await
}

async fn wait_for_state(path: &Path, kind: &str, count: usize) -> Vec<Value> {
    let deadline = Instant::now() + TEST_TIMEOUT;
    loop {
        let matching: Vec<_> = read_state(path)
            .into_iter()
            .filter(|entry| entry["kind"] == kind)
            .collect();
        if matching.len() >= count {
            return matching;
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for {count} {kind} entries; state: {:?}",
            read_state(path)
        );
        sleep(Duration::from_millis(25)).await;
    }
}

fn assert_runtime_owned_environment(
    start: &Value,
    session_id: &str,
    sdk_path: &Path,
    module_path: &Path,
) {
    assert_eq!(start["sessionId"], session_id);
    assert_eq!(
        start["sdkPath"].as_str(),
        Some(sdk_path.to_string_lossy().as_ref())
    );
    assert_eq!(
        start["extensionPath"].as_str(),
        Some(module_path.to_string_lossy().as_ref())
    );
    assert_eq!(start["autoUpdate"], "false");
    assert!(start["cliDistDir"].is_null());
    let parent_pid = start["parentPid"].as_str().unwrap();
    assert_ne!(parent_pid, "provider-must-not-win");
    assert!(parent_pid.parse::<u32>().is_ok());
}

fn json_pid(value: &Value) -> u32 {
    value["pid"].as_u64().unwrap() as u32
}

fn json_parent_pid(value: &Value) -> u32 {
    value["parentPid"].as_str().unwrap().parse().unwrap()
}

fn direct_child_pids(parent_pid: u32) -> Vec<u32> {
    let output = Command::new("ps")
        .args(["-axo", "pid=,ppid="])
        .output()
        .expect("list processes");
    assert!(output.status.success(), "ps failed: {output:?}");
    let mut children: Vec<_> = String::from_utf8(output.stdout)
        .unwrap()
        .lines()
        .filter_map(|line| {
            let mut columns = line.split_whitespace();
            let pid = columns.next()?.parse::<u32>().ok()?;
            let ppid = columns.next()?.parse::<u32>().ok()?;
            (ppid == parent_pid).then_some(pid)
        })
        .collect();
    children.sort_unstable();
    children
}

fn process_exists(pid: u32) -> bool {
    Command::new("kill")
        .args(["-0", &pid.to_string()])
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .is_ok_and(|status| status.success())
}

async fn wait_for_process_exit(pid: u32) {
    let deadline = Instant::now() + TEST_TIMEOUT;
    while process_exists(pid) {
        assert!(Instant::now() < deadline, "process {pid} did not exit");
        sleep(Duration::from_millis(25)).await;
    }
}
