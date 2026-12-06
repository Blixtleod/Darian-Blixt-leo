//! Start JSON-RPC or ACP through an SDK-owned runtime.
//! Run with `--no-default-features --features local-runtime` and a same-checkout `COPILOT_CLI_PATH`.
//! Set `COPILOT_HOME` to a private state directory before running this example.
//! Pass `--acp` for ACP or `--stdio` to serve standard streams until the peer closes input.
//! Pass `--resume=<id-or-prefix>` to preload a session before the JSON-RPC listener becomes ready.

use std::net::SocketAddr;

use copilot_sdk::rpc::{
    HostAcpTransportOptions, HostTransportKind, HostTransportProtocol, HostTransportRequest,
    HostTransportStartResult,
};
use copilot_sdk::{
    Client, ClientOptions, CreateSessionOptions, InProcessRuntimeOptions, RuntimeConnection,
};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;

async fn demonstrate(
    client: &Client,
    home: &std::path::Path,
) -> Result<(), Box<dyn std::error::Error>> {
    let acp = std::env::args().any(|arg| arg == "--acp");
    let stdio = std::env::args().any(|arg| arg == "--stdio");
    let resume = std::env::args().find_map(|arg| arg.strip_prefix("--resume=").map(str::to_owned));
    let mut options = serde_json::json!({
        "protocol": if acp {
            HostTransportProtocol::Acp
        } else {
            HostTransportProtocol::JsonRpc
        },
        "transport": if stdio {
            HostTransportKind::Stdio
        } else {
            HostTransportKind::Tcp
        },
    });
    if acp {
        options["acp"] = serde_json::to_value(HostAcpTransportOptions {
            temp_directory: home.to_string_lossy().into_owned(),
            agent_version: env!("CARGO_PKG_VERSION").to_owned(),
            login_command: "copilot".to_owned(),
            login_args: vec!["login".to_owned()],
            session_defaults: None,
        })?;
    } else {
        options["bootstrap"] = serde_json::json!({});
        if let Some(resume) = resume {
            options["bootstrap"]["resume"] = serde_json::json!(resume);
        }
    }
    // The public request omits the private CLI bootstrap fields.
    let listener: HostTransportStartResult =
        serde_json::from_value(client.call("host.transports.start", Some(options)).await?)?;
    let request = HostTransportRequest {
        transport_id: listener.transport_id,
    };
    if stdio {
        client
            .rpc()
            .host()
            .transports()
            .wait(request.clone())
            .await?;
    } else {
        let address: SocketAddr = listener
            .address
            .ok_or("TCP listener returned no address")?
            .parse()?;
        if acp {
            let mut socket = BufReader::new(TcpStream::connect(address).await?);
            socket.get_mut().write_all(
                b"{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1}}\n",
            ).await?;
            let mut response = String::new();
            socket.read_line(&mut response).await?;
            let response: serde_json::Value = serde_json::from_str(&response)?;
            if response.get("error").is_some() {
                return Err(format!("ACP initialization failed: {response}").into());
            }
            println!("ACP listener initialized through the SDK-owned runtime");
        } else {
            let mut changes = client.subscribe_extension_host_state();
            client
                .set_extension_host_state_notifications_enabled(true)
                .await?;
            let peer = Client::start(
                ClientOptions::new(copilot_sdk::ClientMode::CodingAgent).with_runtime(
                    RuntimeConnection::Tcp(copilot_sdk::TcpRuntimeOptions {
                        host: address.ip().to_string(),
                        port: address.port(),
                        connection_token: None,
                    }),
                ),
            )
            .await?;
            let ping = peer.ping(Some("SDK-owned transport")).await?;
            println!("{}", ping.message);
            let session = peer
                .create_session(
                    CreateSessionOptions::default()
                        .with_enable_config_discovery(false)
                        .with_extensions(|group| group.with_enabled(false)),
                )
                .await?;
            if changes.recv().await.as_ref() != Some(session.id()) {
                return Err("The runtime notified an unexpected session".into());
            }
            println!(
                "The SDK observed the runtime extension state for {}",
                session.id()
            );
            client
                .set_extension_host_state_notifications_enabled(false)
                .await?;
            println!(
                "Created session {} through the SDK-owned listener",
                session.id()
            );
            session.disconnect().await?;
            peer.stop().await?;
        }
    }
    client.rpc().host().transports().stop(request).await?;
    Ok(())
}

#[tokio::main(flavor = "current_thread")]
pub async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let home = std::env::var_os("COPILOT_HOME")
        .map(std::path::PathBuf::from)
        .ok_or("Set COPILOT_HOME to a private state directory")?;
    let client = Client::start(
        ClientOptions::new(copilot_sdk::ClientMode::CodingAgent)
            .with_runtime(RuntimeConnection::InProcess(
                InProcessRuntimeOptions::default()
                    .with_owned(|owned| owned.with_base_directory(&home)),
            ))
            .with_github(|group| group.with_token(""))
            .with_github(|group| group.with_use_logged_in_user(false))
            .with_observability(|group| group.with_disable_client_telemetry(true)),
    )
    .await?;
    let result = demonstrate(&client, &home).await;
    let stopped = client.stop().await;
    if let Err(error) = result {
        if let Err(shutdown) = stopped {
            eprintln!("Runtime shutdown also failed: {shutdown}");
        }
        return Err(error);
    }
    stopped?;
    Ok(())
}
