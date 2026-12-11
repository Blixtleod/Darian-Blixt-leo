use std::ffi::OsString;
use std::net::TcpListener;

use copilot_sdk::rpc::{AccountLoginRequest, AuthIdentity};
use copilot_sdk::{RuntimeConnection, SpawnedTcpRuntimeOptions, TcpRuntimeOptions};

use super::support::{default_event_timeout, with_e2e_context_no_snapshot};

const CONNECTION_TOKEN: &str = "rust-auth-changed-connection";

#[tokio::test]
async fn auth_changes_report_credential_free_login_and_logout() {
    with_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            let token = "github_pat_rust_auth_changed";
            let login = "rust-auth-changed";
            ctx.set_copilot_user_by_token_with_login(token, login);
            // In process, logout reads the keychain policy from the test
            // process, so spawn the runtime with an isolated environment.
            let mut options = ctx
                .client_options_with_transport(RuntimeConnection::for_spawned_stdio(
                    Default::default(),
                ))
                .with_github(|group| group.with_use_logged_in_user(false));
            options
                .runtime
                .as_mut()
                .and_then(RuntimeConnection::child_process_options_mut)
                .and_then(|process| process.env.as_mut())
                .expect("spawned runtime environment")
                .extend(
                    [
                        ("GH_TOKEN", ""),
                        ("GITHUB_TOKEN", ""),
                        ("COPILOT_SDK_AUTH_TOKEN", ""),
                        ("COPILOT_DISABLE_KEYTAR", "1"),
                    ]
                    .map(|(key, value)| (OsString::from(key), OsString::from(value))),
                );
            let client = copilot_sdk::Client::start(options)
                .await
                .expect("start client");
            let mut changes = client.subscribe_auth_changes();
            let account = client.rpc().account();
            assert!(
                account
                    .get_current_auth()
                    .await
                    .expect("current auth")
                    .auth_info
                    .is_none()
            );
            // The signed-out first load is reported, so a consumer can finish
            // its startup gates without an account.
            let startup = tokio::time::timeout(default_event_timeout(), changes.recv())
                .await
                .expect("signed-out startup notification")
                .expect("subscription open");
            assert!(startup.auth_info.is_none());
            assert_eq!(startup.selection_id, None);

            account
                .login(AccountLoginRequest {
                    host: "https://github.com".to_owned(),
                    login: None,
                    token: token.to_owned(),
                })
                .await
                .expect("login");
            let signed_in = tokio::time::timeout(default_event_timeout(), changes.recv())
                .await
                .expect("signed-in notification")
                .expect("subscription open");
            let auth_info = signed_in.auth_info.expect("signed-in account");
            assert_eq!(auth_info.login.as_deref(), Some(login));
            assert!(signed_in.selection_id.is_some());

            account.logout_current().await.expect("logout");
            let signed_out = tokio::time::timeout(default_event_timeout(), changes.recv())
                .await
                .expect("signed-out notification")
                .expect("subscription open");
            assert!(signed_out.auth_info.is_none());
            assert_eq!(signed_out.selection_id, None);
            client.stop().await.expect("stop client");
        })
    })
    .await;
}

#[tokio::test]
async fn subscription_after_start_receives_account_loaded_before_connect() {
    with_e2e_context_no_snapshot(|ctx| {
        Box::pin(async move {
            let token = "github_pat_rust_auth_changed_startup";
            let login = "rust-auth-changed-startup";
            ctx.set_copilot_user_by_token_with_login(token, login);
            let port = free_tcp_port();
            let server = copilot_sdk::Client::start(
                ctx.client_options_with_transport(RuntimeConnection::SpawnedTcp(
                    SpawnedTcpRuntimeOptions {
                        process: Default::default(),
                        port,
                        connection_token: Some(CONNECTION_TOKEN.to_owned()),
                    },
                ))
                .with_github(|group| group.with_token(token)),
            )
            .await
            .expect("start TCP server client");
            let mut server_changes = server.subscribe_auth_changes();
            let loaded = tokio::time::timeout(default_event_timeout(), server_changes.recv())
                .await
                .expect("server account notification")
                .expect("subscription open");
            assert_eq!(copilot_user_login(&loaded.auth_info), Some(login));

            // The runtime already holds the account, so it reports it during
            // the connect handshake, before `Client::start` returns.
            let client = copilot_sdk::Client::start(ctx.client_options_with_transport(
                RuntimeConnection::Tcp(TcpRuntimeOptions {
                    host: "127.0.0.1".to_owned(),
                    port,
                    connection_token: Some(CONNECTION_TOKEN.to_owned()),
                }),
            ))
            .await
            .expect("start external client");
            let mut changes = client.subscribe_auth_changes();

            let startup = tokio::time::timeout(default_event_timeout(), changes.recv())
                .await
                .expect("startup notification")
                .expect("subscription open");
            assert_eq!(copilot_user_login(&startup.auth_info), Some(login));
            assert_eq!(startup.selection_id, loaded.selection_id);
            assert!(startup.selection_id.is_some());
            client.stop().await.expect("stop external client");
            server.stop().await.expect("stop server client");
        })
    })
    .await;
}

fn copilot_user_login(auth_info: &Option<AuthIdentity>) -> Option<&str> {
    auth_info.as_ref()?.copilot_user.as_ref()?.login.as_deref()
}

fn free_tcp_port() -> u16 {
    TcpListener::bind(("127.0.0.1", 0))
        .expect("bind free TCP port")
        .local_addr()
        .expect("local address")
        .port()
}
