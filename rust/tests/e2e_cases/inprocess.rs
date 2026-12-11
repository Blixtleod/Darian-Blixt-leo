use std::sync::Arc;

use copilot_sdk::handler::ApproveAllHandler;
use copilot_sdk::rpc::{
    HostCallbacksRegisterRequest, NameSetRequest, SessionsCheckInUseRequest, SessionsSaveRequest,
};
use copilot_sdk::{
    Client, ClientOptions, CreateSessionOptions, InProcessRuntimeOptions, ResumeSessionOptions,
    RuntimeConnection, RuntimeHostConfiguration, SessionId,
};

use super::support::{E2eContext, with_e2e_context};

/// Starts an in-process client, performs a round-trip, and stops cleanly.
/// Fails hard if the in-process runtime library cannot be loaded.
#[tokio::test]
async fn should_start_ping_and_stop_inprocess_client() {
    with_e2e_context("client", "should_start_ping_and_stop_stdio_client", |ctx| {
        Box::pin(async move {
            let mut sibling_context =
                E2eContext::new_with_cli("client", "should_start_ping_and_stop_stdio_client", None)
                    .await
                    .expect("create sibling context");
            let (client, sibling) = tokio::join!(
                ctx.start_inprocess_client(),
                sibling_context.start_inprocess_client()
            );
            assert_ne!(
                client.in_process_connection_id(),
                sibling.in_process_connection_id()
            );
            let timings = client.startup_timings().expect("startup timings");
            assert!(timings.program_resolve_ms.is_some());
            assert!(timings.process_spawn_ms.is_none());
            assert!(timings.port_wait_ms.is_none());
            assert!(timings.total_ms >= timings.transport_setup_ms);
            assert!(timings.total_ms >= timings.handshake_ms);

            let response = client
                .ping(Some("hello from rust in-process"))
                .await
                .expect("ping over in-process FFI transport");
            assert_eq!(response.message, "pong: hello from rust in-process");
            assert!(!response.timestamp.is_empty());

            let status = client.get_status().await.expect("get status");
            assert!(status.protocol_version > 0);

            let (first, second) =
                tokio::join!(client.ping(Some("first")), sibling.ping(Some("second")));
            assert_eq!(first.expect("first reply").message, "pong: first");
            assert_eq!(second.expect("second reply").message, "pong: second");
            let mut changes = client.subscribe_extension_host_state();
            client
                .set_extension_host_state_notifications_enabled(true)
                .await
                .expect("enable owner notifications");
            let session = client
                .create_session(
                    CreateSessionOptions::default()
                        .with_enable_config_discovery(false)
                        .with_extensions(|group| group.with_enabled(false)),
                )
                .await
                .expect("create a session with extensions disabled");
            assert_eq!(changes.recv().await.as_ref(), Some(session.id()));
            client
                .set_extension_host_state_notifications_enabled(false)
                .await
                .expect("disable owner notifications");
            session.disconnect().await.expect("disconnect the session");
            client.stop().await.expect("stop in-process client");
            assert_eq!(changes.recv().await, None);
            assert_eq!(
                sibling
                    .ping(Some("survivor"))
                    .await
                    .expect("sibling remains live")
                    .message,
                "pong: survivor"
            );
            sibling.stop().await.expect("stop sibling");
            sibling_context
                .cleanup(true)
                .await
                .expect("clean up sibling");
        })
    })
    .await;
}

#[tokio::test]
async fn owned_host_defaults_apply_before_session_creation() {
    struct UnusedExtensionLaunchProvider;

    #[async_trait::async_trait]
    impl copilot_sdk::extension_launch_provider::ExtensionLaunchProvider
        for UnusedExtensionLaunchProvider
    {
        async fn resolve(
            &self,
            _request: copilot_sdk::extension_launch_provider::ExtensionLaunchProviderResolveRequest,
        ) -> copilot_sdk::Result<
            copilot_sdk::extension_launch_provider::ExtensionLaunchProviderResolveResult,
        > {
            Ok(
                copilot_sdk::extension_launch_provider::ExtensionLaunchProviderResolveResult {
                    launch: None,
                },
            )
        }
    }

    super::support::with_dedicated_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            ctx.set_default_copilot_user();
            let configured_home = ctx.home_dir().join("configured-host");
            let sdk_directory = std::path::absolute(
                std::env::var_os("COPILOT_EXTENSION_SDK_PATH")
                    .map(std::path::PathBuf::from)
                    .unwrap_or_else(|| ctx.repo_root().join("nodejs").join("dist")),
            )
            .expect("resolve the staged extension SDK directory");
            assert!(sdk_directory.join("index.js").is_file());
            assert!(sdk_directory.join("extension.js").is_file());
            let host_directory = tempfile::Builder::new()
                .prefix("configured-host-")
                .tempdir_in(sdk_directory.parent().expect("extension SDK has a parent"))
                .expect("create an owned host directory beside the built SDK");
            assert_ne!(
                std::env::current_dir().unwrap(),
                host_directory.path(),
                "the configured host directory must differ from the process directory"
            );
            let relative_sdk_path = std::path::Path::new("..")
                .join(sdk_directory.file_name().expect("extension SDK has a name"));
            assert!(
                !std::env::current_dir()
                    .unwrap()
                    .join(&relative_sdk_path)
                    .join("extension.js")
                    .is_file(),
                "the extension SDK must resolve only against the configured host directory"
            );
            let configuration = RuntimeHostConfiguration {
                config_directory: Some(configured_home.to_string_lossy().into_owned()),
                working_directory: Some(host_directory.path().to_string_lossy().into_owned()),
                persist_unnamed_sessions: Some(true),
                ..Default::default()
            };
            let client = Client::start_with_host_configuration(
                ctx.client_options_with_transport(RuntimeConnection::InProcess(
                    InProcessRuntimeOptions::new(),
                ))
                .with_extensions(|group| group.with_launch_provider(UnusedExtensionLaunchProvider))
                .with_github(|group| group.with_token(super::support::DEFAULT_TEST_TOKEN)),
                configuration,
            )
            .await
            .expect("start configured SDK-owned host");
            // Attached connections cannot specify startup configuration. Check their
            // controller admission at the supported callback registration boundary.
            let attached = ClientOptions::new(copilot_sdk::ClientMode::CodingAgent).with_runtime(
                RuntimeConnection::AttachedInProcess(
                    copilot_sdk::AttachedInProcessRuntimeOptions {
                        server_id: client.in_process_server_id().unwrap(),
                        runtime_library_path: client.in_process_library_path().unwrap(),
                        session_binding: None,
                        run_on_ui_thread: None,
                        file_logging_path: None,
                    },
                ),
            );
            let observer = Client::start(attached).await.expect("attach an observer");
            let error = observer
                .rpc()
                .host()
                .callbacks()
                .register(HostCallbacksRegisterRequest::default())
                .await
                .expect_err("an observer cannot replace the owner's callbacks");
            assert!(
                error.to_string().contains("SDK-owned runtime controller"),
                "{error}"
            );
            let error = observer
                .set_extension_host_state_notifications_enabled(true)
                .await
                .expect_err("an observer cannot enable owner notifications");
            assert!(
                error.to_string().contains("SDK-owned runtime controller"),
                "{error}"
            );
            observer.stop().await.expect("stop the observer");
            let session = client
                .create_session(
                    CreateSessionOptions::default()
                        .with_permissions(|group| {
                            group.with_on_request(Arc::new(ApproveAllHandler))
                        })
                        .with_extensions(|group| {
                            group
                                .with_enabled(true)
                                .with_sdk_path(relative_sdk_path.to_string_lossy().into_owned())
                        })
                        .with_enable_config_discovery(false),
                )
                .await
                .expect("create with host defaults");
            let metadata = session.rpc().metadata().snapshot().await.unwrap();
            assert_eq!(
                std::path::Path::new(&metadata.working_directory),
                host_directory.path()
            );
            super::support::wait_for_condition(
                "configured extension startup to complete",
                || async {
                    let state = client
                        .call(
                            "session.extensions.getHostState",
                            Some(serde_json::json!({ "sessionId": session.id() })),
                        )
                        .await
                        .expect("read the initialized extension host state");
                    assert_eq!(state["userOptedOut"], false, "{state}");
                    !state["initialStartupPending"]
                        .as_bool()
                        .expect("extension host state includes its initial startup flag")
                },
            )
            .await;
            client
                .rpc()
                .sessions()
                .save(SessionsSaveRequest {
                    session_id: session.id().clone(),
                })
                .await
                .expect("flush the session before observing storage");
            let journal = std::fs::read_to_string(
                configured_home
                    .join("session-state")
                    .join(session.id().as_str())
                    .join("events.jsonl"),
            )
            .expect("an unnamed session must persist its initial state");
            assert!(
                journal.lines().any(|line| {
                    serde_json::from_str::<serde_json::Value>(line).unwrap()["type"]
                        == "session.start"
                }),
                "forced persistence must include the initial session event: {journal}"
            );
            // The catalog omits unnamed sessions with only housekeeping events.
            session
                .rpc()
                .name()
                .set(NameSetRequest {
                    name: "Configured host session".to_owned(),
                })
                .await
                .expect("give the persisted session a catalog name");
            assert!(
                client
                    .list_sessions(None)
                    .await
                    .unwrap()
                    .iter()
                    .any(|entry| entry.session_id == session.id()),
                "the host catalog must use the configured store"
            );
            client.stop().await.expect("stop configured host");
        })
    })
    .await;
}

#[tokio::test]
async fn owned_host_mcp_defaults_apply_to_remote_handoff() {
    use std::path::PathBuf;

    use serde_json::json;

    const HARNESS_ENV: &str = "COPILOT_HANDOFF_TEST_HARNESS";
    if let Some(harness) = std::env::var_os(HARNESS_ENV) {
        assert_owned_host_mcp_defaults_handoff(PathBuf::from(harness)).await;
        return;
    }

    super::support::with_dedicated_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            ctx.set_copilot_user_response(super::support::DEFAULT_TEST_TOKEN, json!({
                "login": "host-default-user", "id": 12345, "copilot_plan": "individual_pro",
                "analytics_tracking_id": "host-default-user",
                "endpoints": { "api": ctx.network_fixture_url(), "telemetry": "https://sdk-hydro-collector.example.com" },
            }));
            let logs = [
                json!({ "role": "user", "content": "Retain the remote history.", "source": "string" }),
                json!({ "id": "host-default-reply", "choices": [{ "delta": { "content": "Remote reply." } }] }),
            ].iter().map(|log| format!("data: {log}\n\n")).collect::<String>();
            ctx.configure_network_fixture(&json!({
                "httpResponses": [
                    { "path": "/cmc_internal/api/agents/tasks/host-defaults",
                      "body": { "id": "host-defaults", "sessions": [{ "id": "host-source" }] } },
                    { "path": "/cmc_internal/api/agents/sessions/host-source/logs", "body": logs, "contentType": "text/event-stream" },
                    { "path": "/models", "body": { "data": [{
                        "id": "sdk-handoff-family-model",
                        "name": "Handoff family model",
                        "model_picker_enabled": true,
                        "capabilities": {
                            "type": "chat",
                            "family": "sdk-handoff-family-model",
                            "supports": {},
                            "limits": { "max_context_window_tokens": 128000 },
                        },
                    }] } },
                ],
            })).unwrap();
            std::fs::write(
                ctx.home_dir().join("settings.json"),
                json!({ "modelFamily": "gpt-5.4" }).to_string(),
            ).unwrap();
            for args in [
                vec!["init", "--quiet"],
                vec!["remote", "add", "origin", "https://github.com/test-org/test-repo.git"],
            ] {
                let mut command = std::process::Command::new("git");
                command.args(args).current_dir(ctx.work_dir());
                #[cfg(windows)]
                {
                    use std::os::windows::process::CommandExt;
                    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                    command.creation_flags(CREATE_NO_WINDOW);
                }
                assert!(command.status().unwrap().success());
            }
            // Task transport reads the process proxy and CA, not the SDK host's environment.
            let mut command = tokio::process::Command::new(std::env::current_exe().unwrap());
            command
                .args(["--exact", "e2e_cases::inprocess::owned_host_mcp_defaults_apply_to_remote_handoff", "--nocapture"])
                .current_dir(ctx.work_dir())
                .envs(ctx.environment())
                .env(HARNESS_ENV, ctx.repo_root().join("test/harness"))
                .env("COPILOT_API_URL", ctx.network_fixture_url())
                .env_remove("COPILOT_MC_BASE_URL")
                .env_remove("COPILOT_MC_ACCESS_TOKEN")
                .kill_on_drop(true);
            if let Some(path) = std::env::var_os("COPILOT_CLI_PATH").filter(|path| !path.is_empty()) {
                command.env(
                    "COPILOT_CLI_PATH",
                    std::path::absolute(path).expect("resolve runtime path from the parent cwd"),
                );
            }
            #[cfg(windows)]
            {
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                command.creation_flags(CREATE_NO_WINDOW);
            }
            let output = command.output().await.expect("run isolated handoff helper");
            assert!(output.status.success(), "handoff helper {}\nstdout:\n{}\nstderr:\n{}",
                output.status, String::from_utf8_lossy(&output.stdout), String::from_utf8_lossy(&output.stderr));
            assert!(String::from_utf8_lossy(&output.stdout).contains("test result: ok. 1 passed;"),
                "handoff helper did not run");
        })
    }).await;
}

async fn assert_owned_host_mcp_defaults_handoff(harness: std::path::PathBuf) {
    use std::collections::HashMap;
    use std::panic::AssertUnwindSafe;
    use std::path::PathBuf;

    use copilot_sdk::rpc::{
        SessionHandoffConfirmationRequest, SessionHandoffProgressNotification,
        SessionsOpenProgressStatus, SessionsOpenProgressStep,
    };
    use copilot_sdk::session_handoff::SessionHandoffHandler;
    use futures_util::FutureExt;
    use serde_json::json;

    struct HandoffHandler {
        confirmations: tokio::sync::mpsc::UnboundedSender<SessionHandoffConfirmationRequest>,
        progress: tokio::sync::mpsc::UnboundedSender<SessionHandoffProgressNotification>,
    }

    #[async_trait::async_trait]
    impl SessionHandoffHandler for HandoffHandler {
        async fn confirm(
            &self,
            request: SessionHandoffConfirmationRequest,
        ) -> copilot_sdk::Result<bool> {
            self.confirmations.send(request).unwrap();
            Ok(true)
        }

        async fn progress(
            &self,
            update: SessionHandoffProgressNotification,
        ) -> copilot_sdk::Result<()> {
            self.progress.send(update).unwrap();
            Ok(())
        }
    }

    let home = PathBuf::from(std::env::var_os("COPILOT_HOME").unwrap());
    let work_dir = std::env::current_dir().unwrap();
    let configuration = RuntimeHostConfiguration {
        config_directory: Some(home.to_string_lossy().into_owned()),
        context_management_tools_config_preference: Some(false),
        additional_mcp_servers: Some(HashMap::from([(
            "host-meta".to_owned(),
            json!({
                "command": if cfg!(windows) { "node.exe" } else { "node" },
                "args": [harness.join("test-mcp-meta-echo-server.mjs")],
                "cwd": harness,
                "tools": ["*"],
            }),
        )])),
        ..Default::default()
    };
    let options = ClientOptions::new(copilot_sdk::ClientMode::CodingAgent)
        .with_runtime(RuntimeConnection::InProcess(
            InProcessRuntimeOptions::new().with_owned(|owned| owned.with_base_directory(&home)),
        ))
        .with_github(|group| {
            group
                .with_token(super::support::DEFAULT_TEST_TOKEN)
                .with_use_logged_in_user(false)
        });
    let client = Client::start_with_host_configuration(options, configuration)
        .await
        .unwrap();
    let outcome = AssertUnwindSafe(async {
                let (confirmations, mut confirmed) = tokio::sync::mpsc::unbounded_channel();
                let (progress, mut updates) = tokio::sync::mpsc::unbounded_channel();
                client.register_session_handoff_handler(Arc::new(HandoffHandler {
                    confirmations, progress,
                })).unwrap();
                let callback_id = "rust-host-defaults-handoff";
                let opened = client.call("sessions.open", Some(json!({
                    "kind": "handoff",
                    "callbackId": callback_id,
                    "metadata": {
                        "sessionId": "host-defaults", "resourceId": "host-defaults", "isRemote": true,
                        "startTime": "2026-01-01T00:00:00Z", "modifiedTime": "2026-01-01T00:00:00Z",
                        "remoteSessionIds": ["host-source"], "taskType": "cca",
                        "repository": { "owner": "remote-org", "name": "remote-repo", "branch": "" },
                    },
                    "options": {
                        "workingDirectory": work_dir, "configDirectory": home,
                        "model": "sdk-handoff-family-model", "inference": { "reasoningEffort": "high" },
                        "enableConfigDiscovery": false,
                        "github": { "fetchManagedSettings": false },
                        "hooks": { "enableRepositoryHooks": false },
                    },
                }))).await.unwrap();
                assert_eq!(opened["status"], "handed_off", "{opened}");
                let confirmation = confirmed.recv().await.expect("repository mismatch confirmation");
                assert_eq!(confirmation.callback_id, callback_id);
                assert_eq!(confirmation.local_repo, "test-org/test-repo");
                assert_eq!(confirmation.remote_repo, "remote-org/remote-repo");
                let mut observed = Vec::new();
                loop {
                    let notification = updates.recv().await.expect("handoff progress callback");
                    assert_eq!(notification.callback_id, callback_id);
                    let complete = notification.update.step == SessionsOpenProgressStep::SaveSession
                        && notification.update.status == SessionsOpenProgressStatus::Complete;
                    observed.push(serde_json::to_value(notification.update).unwrap());
                    if complete {
                        break;
                    }
                }
                assert_eq!(json!(observed), opened["progress"]);
                assert!(observed.iter().any(|update|
                    update["step"] == "validate-repo" && update["status"] == "complete"
                        && update["message"].as_str().is_some_and(|message|
                            message.contains("Repository mismatch overridden"))),
                    "the accepted confirmation must reach repository validation: {observed:?}");
                client.call("sessions.open", Some(json!({
                    "kind": "attach", "sessionId": opened["sessionId"],
                }))).await.unwrap();
                let servers = client.call("session.mcp.list", Some(json!({
                    "sessionId": opened["sessionId"],
                }))).await.unwrap();
                assert!(servers["servers"].as_array().unwrap().iter().any(|server| server["name"] == "host-meta"),
                    "handoff omitted the configured host MCP server: {servers}");
            }).catch_unwind().await;
    let stopped = client.stop().await;
    if let Err(panic) = outcome {
        assert!(stopped.is_ok(), "host shutdown also failed: {stopped:?}");
        std::panic::resume_unwind(panic);
    }
    stopped.unwrap();
}

#[tokio::test]
async fn owned_host_resume_claims_storage_before_loading_history() {
    super::support::with_dedicated_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            ctx.set_default_copilot_user();
            let writer = Client::start(
                ctx.client_options_with_transport(RuntimeConnection::SpawnedStdio(
                    Default::default(),
                ))
                .with_github(|group| group.with_token(super::support::DEFAULT_TEST_TOKEN)),
            )
            .await
            .expect("start independent SDK writer");
            let session = writer
                .create_session(
                    ctx.approve_all_session_config()
                        .with_enable_config_discovery(false)
                        .with_name("Resume admission fixture"),
                )
                .await
                .expect("create persisted session");
            let session_id = session.id().clone();
            writer
                .rpc()
                .sessions()
                .save(SessionsSaveRequest {
                    session_id: session_id.clone(),
                })
                .await
                .expect("flush the writer's history");
            let configuration = RuntimeHostConfiguration {
                claim_session_on_resume: Some(true),
                reject_resume_of_session_in_use: Some(true),
                working_directory: Some(ctx.work_dir().to_string_lossy().into_owned()),
                ..Default::default()
            };
            let owner = Client::start_with_host_configuration(
                ctx.client_options_with_transport(RuntimeConnection::InProcess(
                    InProcessRuntimeOptions::new(),
                ))
                .with_github(|group| group.with_token(super::support::DEFAULT_TEST_TOKEN)),
                configuration,
            )
            .await
            .expect("start exclusive SDK-owned host");
            let resume = || {
                ResumeSessionOptions::new(session_id.clone())
                    .with_permissions(|group| group.with_on_request(Arc::new(ApproveAllHandler)))
                    .with_enable_config_discovery(false)
            };
            let error = owner
                .resume_session(resume())
                .await
                .err()
                .expect("another process owns the session");
            assert!(
                error.to_string().contains(&format!(
                    "Session {session_id} is in use by another Copilot process."
                )),
                "{error}"
            );
            writer.stop().await.expect("release the independent writer");

            let resumed = owner.resume_session(resume()).await.expect("cold resume");
            assert_eq!(resumed.id(), &session_id);
            let equivalent_store = owner
                .resume_session(resume().with_config_directory(ctx.home_dir().join(".")))
                .await
                .expect("an equivalent directory spelling must retain the resident store");
            assert_eq!(equivalent_store.id(), &session_id);
            let observer = Client::start(
                ctx.client_options_with_transport(RuntimeConnection::SpawnedStdio(
                    Default::default(),
                ))
                .with_github(|group| group.with_token(super::support::DEFAULT_TEST_TOKEN)),
            )
            .await
            .expect("start independent ownership observer");
            let request = || SessionsCheckInUseRequest {
                session_ids: vec![session_id.to_string()],
            };
            assert_eq!(
                observer
                    .rpc()
                    .sessions()
                    .check_in_use(request())
                    .await
                    .unwrap()
                    .in_use,
                vec![session_id.to_string()],
                "an idle resume must own storage before its first turn"
            );
            let other_store = ctx.home_dir().join("other-store");
            std::fs::create_dir_all(&other_store).unwrap();
            #[cfg(unix)]
            {
                let linked_child = other_store.join("child");
                std::fs::create_dir_all(&linked_child).unwrap();
                let copied_session = other_store.join("session-state").join(session_id.as_str());
                std::fs::create_dir_all(&copied_session).unwrap();
                std::fs::copy(
                    ctx.home_dir()
                        .join("session-state")
                        .join(session_id.as_str())
                        .join("events.jsonl"),
                    copied_session.join("events.jsonl"),
                )
                .unwrap();
                let link = ctx.home_dir().join("store-link");
                std::os::unix::fs::symlink(linked_child, &link).unwrap();
                let result = owner
                    .resume_session(resume().with_config_directory(link.join("..")))
                    .await
                    .expect("discovery changes must preserve the owned resident store");
                assert_eq!(result.id(), &session_id);
                assert_eq!(
                    observer
                        .rpc()
                        .sessions()
                        .check_in_use(request())
                        .await
                        .unwrap()
                        .in_use,
                    vec![session_id.to_string()],
                    "a linked discovery directory must not release the resident store"
                );
                let alias = ctx.home_dir().join("same-store-link");
                std::os::unix::fs::symlink(ctx.home_dir(), &alias).unwrap();
                owner
                    .resume_session(resume().with_config_directory(alias))
                    .await
                    .expect("an alias of the resident store must preserve its ownership");
                assert_eq!(
                    observer
                        .rpc()
                        .sessions()
                        .check_in_use(request())
                        .await
                        .unwrap()
                        .in_use,
                    vec![session_id.to_string()],
                    "an equivalent store alias must not replace its existing lock"
                );
            }
            let resident = owner
                .resume_session(resume().with_config_directory(other_store))
                .await
                .expect("a discovery directory change must retain the resident store");
            assert_eq!(resident.id(), &session_id);
            assert_eq!(
                observer
                    .rpc()
                    .sessions()
                    .check_in_use(request())
                    .await
                    .unwrap()
                    .in_use,
                vec![session_id.to_string()],
                "a discovery directory change must retain existing ownership"
            );

            let unreadable_id = SessionId::new(uuid::Uuid::new_v4().to_string());
            let unreadable = ctx
                .home_dir()
                .join("session-state")
                .join(unreadable_id.as_str());
            std::fs::create_dir_all(unreadable.join("events.jsonl")).unwrap();
            owner
                .resume_session(
                    ResumeSessionOptions::new(unreadable_id.clone()).with_permissions(|group| {
                        group.with_on_request(Arc::new(ApproveAllHandler))
                    }),
                )
                .await
                .err()
                .expect("a history file that is a directory cannot resume");
            assert!(
                observer
                    .rpc()
                    .sessions()
                    .check_in_use(SessionsCheckInUseRequest {
                        session_ids: vec![unreadable_id.to_string()],
                    })
                    .await
                    .unwrap()
                    .in_use
                    .is_empty(),
                "a failed history load must release its new claim"
            );
            owner.stop().await.expect("stop the resumed owner");
            assert!(
                observer
                    .rpc()
                    .sessions()
                    .check_in_use(request())
                    .await
                    .unwrap()
                    .in_use
                    .is_empty(),
                "host shutdown must release resumed storage"
            );
            observer.stop().await.expect("stop the ownership observer");
        })
    })
    .await;
}
