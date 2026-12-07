use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

use copilot_sdk::handler::{ApproveAllHandler, PermissionHandler, PermissionResult};
use copilot_sdk::rpc::{MetadataContextInfoRequest, ModelListRequest};
use copilot_sdk::session::Session;
use copilot_sdk::session_events::{
    SessionCompactionCompleteData, SessionErrorData, SessionEventType, SessionInfoData,
    SessionModelChangeData, SessionResumeData, SessionStartData, SessionWarningData,
    UserMessageData,
};
use copilot_sdk::tool::ToolHandler;
use copilot_sdk::types::LogLevel as SessionLogLevel;
use copilot_sdk::{
    Attachment, AttachmentLineRange, AttachmentSelectionPosition, AttachmentSelectionRange,
    CreateSessionOptions, DefaultAgentConfig, Error, ErrorKind, GitHubReferenceType, LogOptions,
    MessageOptions, PermissionRequestData, RequestId, ResumeSessionOptions, SectionOverride,
    SessionErrorKind, SessionId, SetModelOptions, SystemMessageConfig, Tool, ToolInvocation,
    ToolResult,
};
use futures_util::FutureExt;
use serde_json::{Value, json};

use super::support::{
    E2eContext, assert_uuid_like, assistant_message_content, collect_until_idle, event_types,
    get_system_message, get_tool_names, wait_for_condition, wait_for_event,
};

#[tokio::test]
async fn shouldcreateanddisconnectsessions() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "shouldcreateanddisconnectsessions",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_model("claude-sonnet-5"),
                    )
                    .await
                    .expect("create session");

                assert_uuid_like(session.id());
                let messages = session.get_events().await.expect("get messages");
                assert!(!messages.is_empty(), "expected initial session events");
                let start = messages[0]
                    .typed_data::<SessionStartData>()
                    .expect("session.start data");
                assert_eq!(start.session_id, session.id().clone());

                let raw_events = session.get_raw_events().await.expect("get raw events");
                assert!(
                    !raw_events.is_empty(),
                    "expected initial raw session events"
                );
                assert_eq!(raw_events[0]["type"], "session.start");
                assert_eq!(
                    raw_events[0].get("parentId"),
                    Some(&serde_json::Value::Null)
                );

                session.disconnect().await.expect("disconnect session");
                assert!(
                    session.get_events().await.is_err(),
                    "disconnected session should no longer serve message history"
                );
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_appended_systemmessage_config() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_appended_systemmessage_config",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let suffix = "End each response with the phrase 'Have a nice day!'";
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config().with_system_message(
                            SystemMessageConfig::new()
                                .with_mode("append")
                                .with_content(suffix),
                        ),
                    )
                    .await
                    .expect("create session");

                let content = ask(&session, "What is your full name?").await;
                assert!(content.contains("GitHub"));
                assert!(content.contains("Have a nice day!"));

                let exchanges = ctx.exchanges();
                assert!(!exchanges.is_empty(), "expected captured CAPI exchange");
                let system_message = get_system_message(&exchanges[0]);
                assert!(system_message.contains("GitHub"));
                assert!(system_message.contains(suffix));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_replaced_systemmessage_config() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_replaced_systemmessage_config",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let test_system_message =
                    "You are an assistant called Testy McTestface. Reply succinctly.";
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config().with_system_message(
                            SystemMessageConfig::new()
                                .with_mode("replace")
                                .with_content(test_system_message),
                        ),
                    )
                    .await
                    .expect("create session");

                let content = ask(&session, "What is your full name?").await;
                assert!(!content.contains("GitHub"));
                assert!(content.contains("Testy"));

                let exchanges = ctx.exchanges();
                assert_eq!(get_system_message(&exchanges[0]), test_system_message);

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_customized_systemmessage_config() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_customized_systemmessage_config",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let custom_tone =
                    "Respond in a warm, professional tone. Be thorough in explanations.";
                let appended_content = "Always mention quarterly earnings.";
                let mut sections = HashMap::new();
                sections.insert(
                    "tone".to_string(),
                    SectionOverride {
                        action: Some("replace".to_string()),
                        content: Some(custom_tone.to_string()),
                    },
                );
                sections.insert(
                    "code_change_rules".to_string(),
                    SectionOverride {
                        action: Some("remove".to_string()),
                        content: None,
                    },
                );
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config().with_system_message(
                            SystemMessageConfig::new()
                                .with_mode("customize")
                                .with_sections(sections)
                                .with_content(appended_content),
                        ),
                    )
                    .await
                    .expect("create session");

                session.send_and_wait("Who are you?").await.expect("send");
                let exchanges = ctx.exchanges();
                let system_message = get_system_message(&exchanges[0]);
                assert!(system_message.contains(custom_tone));
                assert!(system_message.contains(appended_content));
                assert!(!system_message.contains("<code_change_instructions>"));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_availabletools() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_availabletools",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_tools(|group| group.with_available_tools(["view", "edit"])),
                    )
                    .await
                    .expect("create session");

                let tool_names = first_request_tool_names(ctx, &session).await;
                assert_eq!(tool_names.len(), 2);
                assert!(tool_names.contains(&"view".to_string()));
                assert!(tool_names.contains(&"edit".to_string()));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_excludedtools() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_excludedtools",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_tools(|group| group.with_excluded_tools(["view"])),
                    )
                    .await
                    .expect("create session");

                let tool_names = first_request_tool_names(ctx, &session).await;
                assert!(!tool_names.contains(&"view".to_string()));
                assert!(tool_names.contains(&"edit".to_string()));
                assert!(tool_names.contains(&"grep".to_string()));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_a_session_with_defaultagent_excludedtools() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_create_a_session_with_defaultagent_excludedtools",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        CreateSessionOptions::default()
                            .with_github(|group| {
                                group.with_token(super::support::DEFAULT_TEST_TOKEN)
                            })
                            .with_permissions(|group| {
                                group.with_on_request(Arc::new(ApproveAllHandler))
                            })
                            .with_tools(|group| group.with_definitions(vec![secret_tool()]))
                            .with_agents(|group| {
                                group.with_default(DefaultAgentConfig {
                                    excluded_tools: Some(vec!["secret_tool".to_string()]),
                                })
                            }),
                    )
                    .await
                    .expect("create session");

                let tool_names = first_request_tool_names(ctx, &session).await;
                assert!(!tool_names.contains(&"secret_tool".to_string()));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_throw_error_when_resuming_non_existent_session() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_throw_error_when_resuming_non_existent_session",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let config = approve_all_resume_options(SessionId::new("non-existent-session-id"));

                assert!(client.resume_session(config).await.is_err());

                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_abort_a_session() {
    super::support::with_shared_e2e_context(&E2E, "session", "should_abort_a_session", |ctx| {
        Box::pin(async move {
            ctx.set_default_copilot_user();
            let client = ctx.start_client().await;
            let session = client
                .create_session(ctx.approve_all_session_config())
                .await
                .expect("create session");
            let tool_start = tokio::spawn(wait_for_event(
                session.subscribe(),
                "tool.execution_start",
                |event| event.parsed_type() == SessionEventType::ToolExecutionStart,
            ));
            let idle = tokio::spawn(wait_for_event(
                session.subscribe(),
                "session.idle after abort",
                |event| event.parsed_type() == SessionEventType::SessionIdle,
            ));

            session
                .send("run the shell command 'sleep 100' (note this works on both bash and PowerShell)")
                .await
                .expect("send");
            tool_start.await.expect("tool start task");

            session.abort().await.expect("abort session");
            idle.await.expect("idle task");

            let messages = session.get_events().await.expect("get messages");
            assert!(messages
                .iter()
                .any(|event| event.parsed_type() == SessionEventType::Abort));
            let answer_events = session.subscribe();
            session
                .send("What is 2+2?")
                .await
                .expect("send after abort");
            let answer = wait_for_event(
                answer_events,
                "assistant message after abort",
                |event| event.parsed_type() == SessionEventType::AssistantMessage,
            )
            .await;
            assert!(assistant_message_content(&answer).contains('4'));

            session.disconnect().await.expect("disconnect session");
            client.stop().await.expect("stop client");
        })
    })
    .await;
}

#[tokio::test]
async fn should_resume_a_session_using_the_same_client() {
    super::support::with_dedicated_e2e_context(
        "session",
        "should_resume_a_session_using_the_same_client",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let session_id =
                    SessionId::from(format!("e2e-new-client-{}", uuid::Uuid::new_v4().simple()));
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_session_id(session_id.clone()),
                    )
                    .await
                    .expect("create session");
                assert_eq!(session.id(), &session_id);

                assert!(ask(&session, "What is 1+1?").await.contains('2'));

                session
                    .disconnect()
                    .await
                    .expect("disconnect first session");
                let resumed = client
                    .resume_session(approve_all_resume_options(session_id.clone()))
                    .await
                    .expect("resume session");
                assert_eq!(resumed.id(), &session_id);

                assert!(
                    ask(&resumed, "Now if you double that, what do you get?")
                        .await
                        .contains('4')
                );

                resumed
                    .disconnect()
                    .await
                    .expect("disconnect resumed session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_resume_a_session_using_a_new_client() {
    super::support::with_dedicated_e2e_context(
        "session",
        "should_resume_a_session_using_a_new_client",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let session_id = session.id().clone();

                assert!(ask(&session, "What is 1+1?").await.contains('2'));
                session
                    .disconnect()
                    .await
                    .expect("disconnect first session");
                client.stop().await.expect("stop first client");

                let new_client = ctx.start_client().await;
                let resumed = new_client
                    .resume_session(
                        approve_all_resume_options(session_id.clone())
                            .with_continue_pending_work(true),
                    )
                    .await
                    .expect("resume session");
                assert_eq!(resumed.id(), &session_id);

                let messages = resumed.get_events().await.expect("get messages");
                assert!(
                    messages
                        .iter()
                        .any(|event| event.parsed_type() == SessionEventType::UserMessage)
                );
                let resume = messages
                    .iter()
                    .find(|event| event.parsed_type() == SessionEventType::SessionResume)
                    .and_then(|event| event.typed_data::<SessionResumeData>())
                    .expect("session.resume event");
                assert_eq!(resume.continue_pending_work, Some(true));

                assert!(
                    ask(&resumed, "Now if you double that, what do you get?")
                        .await
                        .contains('4')
                );

                resumed
                    .disconnect()
                    .await
                    .expect("disconnect resumed session");
                new_client.stop().await.expect("stop new client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn send_returns_immediately_while_events_stream_in_background() {
    struct GatedPermissionHandler {
        entered: tokio::sync::Notify,
        release: tokio::sync::Mutex<Option<tokio::sync::oneshot::Receiver<()>>>,
    }

    #[async_trait::async_trait]
    impl PermissionHandler for GatedPermissionHandler {
        async fn handle(
            &self,
            _session_id: SessionId,
            _request_id: RequestId,
            _data: PermissionRequestData,
        ) -> PermissionResult {
            let release = self.release.lock().await.take();
            if let Some(release) = release {
                self.entered.notify_one();
                release.await.expect("release permission handler");
            }
            PermissionResult::approve_once()
        }
    }

    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "send_returns_immediately_while_events_stream_in_background",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let (release_tx, release_rx) = tokio::sync::oneshot::channel();
                let permission_handler = Arc::new(GatedPermissionHandler {
                    entered: tokio::sync::Notify::new(),
                    release: tokio::sync::Mutex::new(Some(release_rx)),
                });
                let session = client
                    .create_session(ctx.approve_all_session_config().with_permissions(|group| {
                        group.with_on_request(permission_handler.clone())
                    }))
                    .await
                    .expect("create session");
                let mut events = session.subscribe();

                tokio::time::timeout(Duration::from_secs(30), async {
                    session
                        .send("Run 'sleep 2 && echo done'")
                        .await
                        .expect("send");
                    permission_handler.entered.notified().await;
                })
                .await
                .expect("send must return while the permission handler holds the turn");

                // The permission gate, not the command's sleep, prevents idle
                // even if the caller is delayed after send returns.
                let mut observed = Vec::new();
                while let Some(Ok(event)) = events.recv().now_or_never() {
                    observed.push(event);
                }
                assert!(
                    !event_types(&observed).contains(&"session.idle"),
                    "send returned only after the turn went idle"
                );

                release_tx.send(()).expect("release permission handler");
                observed.extend(collect_until_idle(events).await);
                let types = event_types(&observed);
                assert!(types.contains(&"assistant.message"));
                assert!(types.contains(&"session.idle"));
                let assistant = observed
                    .iter()
                    .rev()
                    .find(|event| event.parsed_type() == SessionEventType::AssistantMessage)
                    .expect("assistant.message");
                assert!(assistant_message_content(assistant).contains("done"));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn sendandwait_blocks_until_session_idle_and_returns_final_assistant_message() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "sendandwait_blocks_until_session_idle_and_returns_final_assistant_message",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let mut events = session.subscribe();

                let response = session
                    .send_and_wait("What is 2+2?")
                    .await
                    .expect("send")
                    .expect("assistant message");
                assert_eq!(response.parsed_type(), SessionEventType::AssistantMessage);
                assert!(assistant_message_content(&response).contains('4'));

                let mut observed = Vec::new();
                loop {
                    let event = events
                        .recv()
                        .now_or_never()
                        .expect("terminal event must already be queued when send_and_wait returns")
                        .expect("receive queued event");
                    let is_idle = event.parsed_type() == SessionEventType::SessionIdle
                        && event.agent_id.as_deref().is_none_or(str::is_empty);
                    observed.push(event);
                    if is_idle {
                        break;
                    }
                }
                let types = event_types(&observed);
                assert!(types.contains(&"assistant.message"));
                assert!(types.contains(&"session.idle"));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_get_session_metadata_by_id() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_get_session_metadata_by_id",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let session_id = session.id().clone();

                session.send_and_wait("Say hello").await.expect("send");
                wait_for_condition("session metadata to persist", || {
                    let client = client.clone();
                    let session_id = session_id.clone();
                    async move {
                        client
                            .get_session_metadata(&session_id)
                            .await
                            .is_ok_and(|metadata| metadata.is_some())
                    }
                })
                .await;

                let metadata = client
                    .get_session_metadata(&session_id)
                    .await
                    .expect("get metadata")
                    .expect("session metadata");
                assert_eq!(metadata.session_id, session_id);
                assert!(!metadata.start_time.is_empty());
                assert!(!metadata.modified_time.is_empty());
                assert!(
                    client
                        .get_session_metadata(&copilot_sdk::SessionId::new(
                            "non-existent-session-id"
                        ))
                        .await
                        .expect("get missing metadata")
                        .is_none()
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn sendandwait_throws_on_timeout() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "sendandwait_throws_on_timeout",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let idle = tokio::spawn(wait_for_event(
                    session.subscribe(),
                    "session.idle after timeout abort",
                    |event| event.parsed_type() == SessionEventType::SessionIdle,
                ));

                let error = session
                    .send_and_wait(
                        MessageOptions::new("Run 'sleep 2 && echo done'")
                            .with_wait_timeout(Duration::from_millis(100)),
                    )
                    .await
                    .expect_err("send_and_wait should time out");
                assert!(error.to_string().contains("timed out"));

                session.abort().await.expect("abort session");
                idle.await.expect("idle task");
                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_create_session_with_custom_config_dir() {
    super::support::with_dedicated_group_e2e_context(
        &E2E,
        "session",
        "should_create_session_with_custom_config_dir",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let custom_config_dir = ctx.work_dir().join("custom-config");
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_config_directory(custom_config_dir.clone()),
                    )
                    .await
                    .expect("create session");
                assert_uuid_like(session.id());

                assert!(ask(&session, "What is 1+1?").await.contains('2'));
                // The CLI keeps this session's state under the configured
                // directory instead of its default location.
                let events_log = custom_config_dir
                    .join("session-state")
                    .join(session.id().as_str())
                    .join("events.jsonl");
                assert!(events_log.is_file(), "{}", events_log.display());

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_set_model_with_reasoningeffort() {
    super::support::with_dedicated_group_e2e_context(
        &E2E,
        "session",
        "should_set_model_with_reasoningeffort",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let model_changed = tokio::spawn(wait_for_event(
                    session.subscribe(),
                    "session.model_change with reasoning effort",
                    |event| event.parsed_type() == SessionEventType::SessionModelChange,
                ));

                session
                    .set_model(
                        "gpt-5.4",
                        Some(SetModelOptions::default().with_reasoning_effort("high")),
                    )
                    .await
                    .expect("set model");
                let event = model_changed.await.expect("model change task");
                let data = event
                    .typed_data::<SessionModelChangeData>()
                    .expect("session.model_change data");
                assert_eq!(data.new_model, "gpt-5.4");
                assert_eq!(data.reasoning_effort.as_deref(), Some("high"));

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

async fn current_model(session: &Session) -> Option<String> {
    session
        .rpc()
        .model()
        .get_current()
        .await
        .expect("get current model")
        .model_id
}

async fn compactions(session: &Session) -> Vec<SessionCompactionCompleteData> {
    session
        .get_events()
        .await
        .expect("get events")
        .iter()
        .filter(|event| event.parsed_type() == SessionEventType::SessionCompactionComplete)
        .map(|event| {
            event
                .typed_data::<SessionCompactionCompleteData>()
                .expect("session.compaction_complete data")
        })
        .collect()
}

// The snapshot gives gpt-5.4 a 1,000-token prompt limit, so switching to it
// needs the conversation compacted first.
#[tokio::test]
async fn should_report_a_model_switch_confirmation_and_apply_the_decision() {
    super::support::with_dedicated_group_e2e_context(
        &E2E,
        "session",
        "should_report_a_model_switch_confirmation_and_apply_the_decision",
        |ctx| {
            Box::pin(async move {
                ctx.configure_replay_only_snapshot(
                    "session",
                    "should_report_a_model_switch_confirmation_and_apply_the_decision",
                );
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(
                        ctx.approve_all_session_config()
                            .with_model("claude-sonnet-5"),
                    )
                    .await
                    .expect("create session");
                let answer = session
                    .send_and_wait("What is 1+1?")
                    .await
                    .expect("send")
                    .expect("assistant message");
                assert!(assistant_message_content(&answer).contains('2'));
                // The switch preflight reads the target's limit from the session's model
                // list; refetch it and wait until the session sees this snapshot's limit.
                session
                    .rpc()
                    .model()
                    .list_with_params(ModelListRequest {
                        skip_cache: Some(true),
                    })
                    .await
                    .expect("list models");
                wait_for_condition("the snapshot's gpt-5.4 prompt limit", || async {
                    session
                        .rpc()
                        .metadata()
                        .context_info(MetadataContextInfoRequest {
                            selected_model: Some("gpt-5.4".to_owned()),
                            ..Default::default()
                        })
                        .await
                        .expect("context info")
                        .context_info
                        .is_some_and(|info| info.prompt_token_limit == 1000)
                })
                .await;

                let error = session
                    .set_model("gpt-5.4", None)
                    .await
                    .expect_err("a switch that needs compaction must not report success");
                assert_eq!(
                    error.kind(),
                    &ErrorKind::Session(SessionErrorKind::ModelSwitchConfirmationRequired)
                );
                let result = error
                    .model_switch_result()
                    .expect("the error carries the runtime result");
                assert_eq!(result.status.as_deref(), Some("confirmation_required"));
                let confirmation = result.confirmation.as_ref().expect("confirmation");
                assert!(!confirmation.target_model_display_name.is_empty());
                assert!(confirmation.target_limit > 0.0);
                assert!(confirmation.current_tokens > confirmation.target_limit);
                assert_eq!(
                    current_model(&session).await.as_deref(),
                    Some("claude-sonnet-5")
                );

                let cancelled = session
                    .switch_model("gpt-5.4", None, Some("cancel"))
                    .await
                    .expect("cancel the switch");
                assert_eq!(cancelled.status.as_deref(), Some("cancelled"));
                assert_eq!(
                    current_model(&session).await.as_deref(),
                    Some("claude-sonnet-5")
                );
                assert!(compactions(&session).await.is_empty());

                let applied = session
                    .switch_model("gpt-5.4", None, Some("compact"))
                    .await
                    .expect("compact and switch");
                assert_eq!(applied.status.as_deref(), Some("applied"));
                assert_eq!(current_model(&session).await.as_deref(), Some("gpt-5.4"));
                wait_for_condition("the switch compaction in history", || async {
                    !compactions(&session).await.is_empty()
                })
                .await;
                let compactions = compactions(&session).await;
                assert_eq!(compactions.len(), 1);
                assert!(compactions[0].success);
                assert!(
                    compactions[0]
                        .summary_content
                        .as_deref()
                        .is_some_and(|summary| summary.contains("MODEL_SWITCH_SUMMARY"))
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_log_messages_at_various_levels() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_log_messages_at_various_levels",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");
                let mut events = session.subscribe();

                session.log("Info message", None).await.expect("info log");
                session
                    .log(
                        "Warning message",
                        Some(LogOptions::default().with_level(SessionLogLevel::Warning)),
                    )
                    .await
                    .expect("warning log");
                session
                    .log(
                        "Error message",
                        Some(LogOptions::default().with_level(SessionLogLevel::Error)),
                    )
                    .await
                    .expect("error log");
                session
                    .log(
                        "Ephemeral message",
                        Some(LogOptions::default().with_ephemeral(true)),
                    )
                    .await
                    .expect("ephemeral log");

                let mut observed = Vec::new();
                tokio::time::timeout(Duration::from_secs(10), async {
                    while observed.len() < 4 {
                        let event = events.recv().await.expect("session event");
                        if matches!(
                            event.parsed_type(),
                            SessionEventType::SessionInfo
                                | SessionEventType::SessionWarning
                                | SessionEventType::SessionError
                        ) {
                            observed.push(event);
                        }
                    }
                })
                .await
                .expect("log events");

                let info = observed
                    .iter()
                    .find(|event| {
                        event
                            .typed_data::<SessionInfoData>()
                            .is_some_and(|data| data.message == "Info message")
                    })
                    .expect("info message");
                assert_eq!(
                    info.typed_data::<SessionInfoData>()
                        .expect("info data")
                        .info_type,
                    "notification"
                );
                let warning = observed
                    .iter()
                    .find(|event| {
                        event
                            .typed_data::<SessionWarningData>()
                            .is_some_and(|data| data.message == "Warning message")
                    })
                    .expect("warning message");
                assert_eq!(
                    warning
                        .typed_data::<SessionWarningData>()
                        .expect("warning data")
                        .warning_type,
                    "notification"
                );
                let error = observed
                    .iter()
                    .find(|event| {
                        event
                            .typed_data::<SessionErrorData>()
                            .is_some_and(|data| data.message == "Error message")
                    })
                    .expect("error message");
                assert_eq!(
                    error
                        .typed_data::<SessionErrorData>()
                        .expect("error data")
                        .error_type,
                    "notification"
                );
                let ephemeral = observed
                    .iter()
                    .find(|event| {
                        event
                            .typed_data::<SessionInfoData>()
                            .is_some_and(|data| data.message == "Ephemeral message")
                    })
                    .expect("ephemeral message");
                assert_eq!(ephemeral.ephemeral, Some(true));
                for persisted in [info, warning, error] {
                    assert_ne!(persisted.ephemeral, Some(true), "{}", persisted.event_type);
                }

                // Only the persisted messages reach the session's history.
                let history = session.get_events().await.expect("session history");
                let logged: Vec<&str> = history
                    .iter()
                    .filter_map(|event| {
                        event
                            .data
                            .get("message")
                            .and_then(|message| message.as_str())
                    })
                    .filter(|message| message.ends_with(" message"))
                    .collect();
                assert_eq!(logged, ["Info message", "Warning message", "Error message"]);

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_send_with_file_attachment() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_send_with_file_attachment",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let file_path = ctx.work_dir().join("attached-file.txt");
                std::fs::write(&file_path, "FILE_ATTACHMENT_SENTINEL")
                    .expect("write attached file");
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");

                session
                    .send_and_wait(
                        MessageOptions::new("Read the attached file and reply with its contents.")
                            .with_attachments(vec![Attachment::File {
                                path: file_path.clone(),
                                display_name: Some("attached-file.txt".to_string()),
                                line_range: Some(AttachmentLineRange { start: 1, end: 1 }),
                            }]),
                    )
                    .await
                    .expect("send");

                let attachments = latest_user_attachments(&session).await;
                assert_eq!(attachments.len(), 1);
                assert_eq!(
                    attachments[0].get("displayName").and_then(Value::as_str),
                    Some("attached-file.txt")
                );
                assert_eq!(
                    attachments[0].get("path").and_then(Value::as_str),
                    Some(file_path.to_string_lossy().as_ref())
                );
                assert_eq!(
                    attachments[0]
                        .get("lineRange")
                        .and_then(|value| value.get("start"))
                        .and_then(serde_json::Value::as_u64),
                    Some(1)
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_send_with_directory_attachment() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_send_with_directory_attachment",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let directory_path = ctx.work_dir().join("attached-directory");
                std::fs::create_dir(&directory_path).expect("create attached directory");
                std::fs::write(
                    directory_path.join("readme.txt"),
                    "DIRECTORY_ATTACHMENT_SENTINEL",
                )
                .expect("write attached directory file");
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");

                session
                    .send_and_wait(
                        MessageOptions::new("List the attached directory.").with_attachments(vec![
                            Attachment::Directory {
                                path: directory_path.clone(),
                                display_name: Some("attached-directory".to_string()),
                            },
                        ]),
                    )
                    .await
                    .expect("send");

                let attachments = latest_user_attachments(&session).await;
                assert_eq!(attachments.len(), 1);
                assert_eq!(
                    attachments[0].get("displayName").and_then(Value::as_str),
                    Some("attached-directory")
                );
                assert_eq!(
                    attachments[0].get("path").and_then(Value::as_str),
                    Some(directory_path.to_string_lossy().as_ref())
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_send_with_selection_attachment() {
    super::support::with_shared_e2e_context(
        &E2E,
        "session",
        "should_send_with_selection_attachment",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let file_path = std::path::PathBuf::from("selected-file.cs");
                let absolute_file_path = ctx.work_dir().join(&file_path);
                std::fs::write(
                    &absolute_file_path,
                    "class C { string Value = \"SELECTION_SENTINEL\"; }",
                )
                .expect("write selection file");
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");

                session
                    .send_and_wait(
                        MessageOptions::new("Summarize the selected code.").with_attachments(vec![
                            Attachment::Selection {
                                file_path: file_path.clone(),
                                text: "string Value = \"SELECTION_SENTINEL\";".to_string(),
                                display_name: Some("selected-file.cs".to_string()),
                                selection: AttachmentSelectionRange {
                                    start: AttachmentSelectionPosition {
                                        line: 1,
                                        character: 10,
                                    },
                                    end: AttachmentSelectionPosition {
                                        line: 1,
                                        character: 45,
                                    },
                                },
                            },
                        ]),
                    )
                    .await
                    .expect("send");

                let attachment = latest_user_attachments(&session)
                    .await
                    .into_iter()
                    .next()
                    .expect("attachment");
                assert_eq!(
                    attachment.get("displayName").and_then(Value::as_str),
                    Some("selected-file.cs")
                );
                assert_eq!(
                    attachment.get("filePath").and_then(Value::as_str),
                    Some(file_path.to_string_lossy().as_ref())
                );
                assert_eq!(
                    attachment.get("text").and_then(Value::as_str),
                    Some("string Value = \"SELECTION_SENTINEL\";")
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

#[tokio::test]
async fn should_send_with_github_reference_attachment() {
    super::support::with_shared_e2e_context(&E2E,
        "session",
        "should_send_with_github_reference_attachment",
        |ctx| {
            Box::pin(async move {
                ctx.set_default_copilot_user();
                let client = ctx.start_client().await;
                let session = client
                    .create_session(ctx.approve_all_session_config())
                    .await
                    .expect("create session");

                session
                    .send_and_wait(MessageOptions::new("Using only the GitHub reference metadata in this message, summarize the reference. Do not call any tools.").with_attachments(vec![
                        Attachment::GitHubReference {
                            number: 1234,
                            reference_type: GitHubReferenceType::Issue,
                            state: "open".to_string(),
                            title: "Add E2E attachment coverage".to_string(),
                            url: "https://github.com/github/copilot-sdk/issues/1234".to_string(),
                        },
                    ]))
                    .await
                    .expect("send");

                let attachment = latest_user_attachments(&session).await.into_iter().next().expect("attachment");
                assert_eq!(
                    attachment
                        .get("number")
                        .and_then(serde_json::Value::as_u64),
                    Some(1234)
                );
                assert_eq!(
                    attachment
                        .get("referenceType").and_then(Value::as_str),
                    Some("issue")
                );
                assert_eq!(
                    attachment.get("state").and_then(Value::as_str),
                    Some("open")
                );
                assert_eq!(
                    attachment.get("title").and_then(Value::as_str),
                    Some("Add E2E attachment coverage")
                );

                session.disconnect().await.expect("disconnect session");
                client.stop().await.expect("stop client");
            })
        },
    )
    .await;
}

async fn ask(session: &Session, prompt: &str) -> String {
    let answer = session
        .send_and_wait(prompt)
        .await
        .expect("send")
        .expect("assistant message");
    assistant_message_content(&answer)
}

fn approve_all_resume_options(session_id: SessionId) -> ResumeSessionOptions {
    ResumeSessionOptions::new(session_id)
        .with_permissions(|group| group.with_on_request(Arc::new(ApproveAllHandler)))
        .with_github(|group| group.with_token(super::support::DEFAULT_TEST_TOKEN))
}

/// Sends a prompt and returns the tool names from the first captured CAPI request.
async fn first_request_tool_names(ctx: &E2eContext, session: &Session) -> Vec<String> {
    session.send("What is 1+1?").await.expect("send");
    wait_for_condition("captured CAPI exchange", || async {
        !ctx.exchanges().is_empty()
    })
    .await;
    get_tool_names(&ctx.exchanges()[0])
}

async fn latest_user_message(session: &Session) -> copilot_sdk::SessionEvent {
    session
        .get_events()
        .await
        .expect("get messages")
        .into_iter()
        .rev()
        .find(|event| event.parsed_type() == SessionEventType::UserMessage)
        .expect("user.message")
}

async fn latest_user_attachments(session: &Session) -> Vec<Value> {
    latest_user_message(session)
        .await
        .typed_data::<UserMessageData>()
        .expect("user message data")
        .attachments
        .expect("attachments")
}

fn secret_tool() -> Tool {
    Tool::new("secret_tool")
        .with_description("A secret tool hidden from the default agent")
        .with_parameters(json!({
            "type": "object",
            "properties": {
                "input": { "type": "string" }
            },
            "required": ["input"]
        }))
        .with_handler(Arc::new(SecretTool))
}

struct SecretTool;

#[async_trait::async_trait]
impl ToolHandler for SecretTool {
    async fn call(&self, _invocation: ToolInvocation) -> Result<ToolResult, Error> {
        Ok(ToolResult::Text("SECRET".to_string()))
    }
}

static E2E: super::support::SharedE2eGroup =
    super::support::SharedE2eGroup::standard("session", 20);
