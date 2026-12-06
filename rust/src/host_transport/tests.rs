#![cfg(test)]

use std::time::Duration;

use serde_json::json;
use tokio::sync::mpsc;
use tokio_util::sync::CancellationToken;

use crate::jsonrpc::JsonRpcClient;
use crate::rpc::{HostTransportKind, HostTransportProtocol, HostTransportStartRequest};
use crate::{Client, ClientMode};

#[cfg(feature = "local-runtime")]
struct WarningCapture(mpsc::UnboundedSender<String>);

#[cfg(feature = "local-runtime")]
impl tracing::Subscriber for WarningCapture {
    fn enabled(&self, metadata: &tracing::Metadata<'_>) -> bool {
        *metadata.level() == tracing::Level::WARN && metadata.target().ends_with("::host_transport")
    }

    fn new_span(&self, _: &tracing::span::Attributes<'_>) -> tracing::span::Id {
        tracing::span::Id::from_u64(1)
    }

    fn record(&self, _: &tracing::span::Id, _: &tracing::span::Record<'_>) {}
    fn record_follows_from(&self, _: &tracing::span::Id, _: &tracing::span::Id) {}
    fn enter(&self, _: &tracing::span::Id) {}
    fn exit(&self, _: &tracing::span::Id) {}

    fn event(&self, event: &tracing::Event<'_>) {
        let mut fields = WarningFields(String::new());
        event.record(&mut fields);
        let _ = self.0.send(fields.0);
    }
}

#[cfg(feature = "local-runtime")]
struct WarningFields(String);

#[cfg(feature = "local-runtime")]
impl tracing::field::Visit for WarningFields {
    fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn std::fmt::Debug) {
        use std::fmt::Write;
        write!(&mut self.0, "{}={value:?};", field.name()).unwrap();
    }
}

#[cfg(feature = "local-runtime")]
#[tokio::test]
async fn dropped_start_reports_canceled_bootstrap_cleanup_failure() {
    tokio::time::timeout(Duration::from_secs(5), async {
        let (warnings, mut warning_rx) = mpsc::unbounded_channel();
        let _capture = tracing::subscriber::set_default(WarningCapture(warnings));
        let (local, remote) = tokio::io::duplex(8192);
        let (reader, writer) = tokio::io::split(local);
        let (remote_reader, remote_writer) = tokio::io::split(remote);
        let cwd = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let client = Client::from_streams(ClientMode::CodingAgent, reader, writer, cwd).unwrap();
        let (notifications, mut notification_rx) = mpsc::unbounded_channel();
        let (requests, mut request_rx) = mpsc::unbounded_channel();
        let peer = JsonRpcClient::new(remote_writer, remote_reader, notifications, requests);
        let running_client = client.clone();
        let payload = json!({
            "protocol": "json-rpc",
            "transport": "tcp",
            "bootstrap": {"resume": "managed-session"},
        });
        assert!(!crate::cli_host::host_transport_opens_managed_session(&payload).unwrap());
        let expected_payload = payload.clone();
        let start = tokio::spawn(async move {
            crate::cli_host::start_host_transport(
                &running_client,
                payload,
                CancellationToken::new(),
            ).await
        });
        let request = request_rx.recv().await.unwrap();
        assert_eq!(request.params, Some(expected_payload));
        start.abort();
        assert!(start.await.unwrap_err().is_cancelled());
        assert_eq!(notification_rx.recv().await.unwrap().method, "$/cancelRequest");
        peer.write(&json!({
            "jsonrpc": "2.0", "id": request.id,
            "error": {"code": -32800, "message": "Request cancelled; transport completion: fixture cleanup failed"},
        }))
        .await
        .unwrap();
        let warning = warning_rx.recv().await.unwrap();
        assert!(warning.contains("Canceled listener startup failed"), "{warning}");
        assert!(warning.contains("fixture cleanup failed"), "{warning}");
        client.force_stop();
    })
    .await
    .expect("dropped listener startup must report its cleanup failure");
}

#[tokio::test]
async fn typed_start_cleans_up_late_success_after_cancellation_or_drop() {
    for (drop_future, fail_cleanup) in [(false, false), (true, false), (false, true)] {
        tokio::time::timeout(Duration::from_secs(5), async {
            let (local, remote) = tokio::io::duplex(8192);
            let (reader, writer) = tokio::io::split(local);
            let (remote_reader, remote_writer) = tokio::io::split(remote);
            let cwd = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
            let client = Client::from_streams(ClientMode::CodingAgent, reader, writer, cwd).unwrap();
            let (notifications, mut notification_rx) = mpsc::unbounded_channel();
            let (requests, mut request_rx) = mpsc::unbounded_channel();
            let peer = JsonRpcClient::new(remote_writer, remote_reader, notifications, requests);
            let cancellation = CancellationToken::new();
            let running_cancellation = cancellation.clone();
            let running_client = client.clone();
            let start = tokio::spawn(async move {
                running_client
                    .rpc()
                    .host()
                    .transports()
                    .start_with_cancellation(
                        HostTransportStartRequest {
                            protocol: HostTransportProtocol::JsonRpc,
                            transport: HostTransportKind::Tcp,
                            ..Default::default()
                        },
                        running_cancellation,
                    )
                    .await
            });
            let request = request_rx.recv().await.unwrap();
            assert_eq!(request.method, "host.transports.start");
            if drop_future {
                start.abort();
            } else {
                cancellation.cancel();
            }
            let cancel = notification_rx.recv().await.unwrap();
            assert_eq!(cancel.method, "$/cancelRequest");
            assert_eq!(cancel.params, Some(json!({"id": request.id})));
            peer.write(&json!({
                "jsonrpc": "2.0", "id": request.id,
                "result": {"transportId": "only-the-new-listener"},
            }))
            .await
            .unwrap();
            let stop = request_rx.recv().await.unwrap();
            assert_eq!(stop.method, "host.transports.stop");
            assert_eq!(stop.params, Some(json!({"transportId": "only-the-new-listener"})));
            let reply = if fail_cleanup {
                json!({"jsonrpc": "2.0", "id": stop.id, "error": {"code": -32000, "message": "listener cleanup failed"}})
            } else {
                json!({"jsonrpc": "2.0", "id": stop.id, "result": {}})
            };
            peer.write(&reply).await.unwrap();
            if drop_future {
                assert!(start.await.unwrap_err().is_cancelled());
            } else {
                let error = start.await.unwrap().unwrap_err();
                if fail_cleanup {
                    assert!(error.to_string().contains("listener cleanup failed"), "{error}");
                } else {
                    assert!(!error.is_transport_failure(), "{error}");
                    assert_eq!(error.rpc_code(), Some(-32800));
                }
            }

            client.force_stop();
        })
        .await
        .expect("typed transport cancellation must settle");
    }
}

#[cfg(feature = "local-runtime")]
#[tokio::test]
async fn dropped_start_reports_cleanup_failure_after_stop_is_admitted() {
    tokio::time::timeout(Duration::from_secs(5), async {
        let (warnings, mut warning_rx) = mpsc::unbounded_channel();
        let _capture = tracing::subscriber::set_default(WarningCapture(warnings));
        let (local, remote) = tokio::io::duplex(8192);
        let (reader, writer) = tokio::io::split(local);
        let (remote_reader, remote_writer) = tokio::io::split(remote);
        let cwd = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let client = Client::from_streams(ClientMode::CodingAgent, reader, writer, cwd).unwrap();
        let (notifications, mut notification_rx) = mpsc::unbounded_channel();
        let (requests, mut request_rx) = mpsc::unbounded_channel();
        let peer = JsonRpcClient::new(remote_writer, remote_reader, notifications, requests);
        let cancellation = CancellationToken::new();
        let running_cancellation = cancellation.clone();
        let running_client = client.clone();
        let start = tokio::spawn(async move {
            running_client
                .rpc()
                .host()
                .transports()
                .start_with_cancellation(
                    HostTransportStartRequest {
                        protocol: HostTransportProtocol::JsonRpc,
                        transport: HostTransportKind::Tcp,
                        ..Default::default()
                    },
                    running_cancellation,
                )
                .await
        });
        let request = request_rx.recv().await.unwrap();
        assert_eq!(request.method, "host.transports.start");
        cancellation.cancel();
        assert_eq!(
            notification_rx.recv().await.unwrap().method,
            "$/cancelRequest"
        );
        peer.write(&json!({
            "jsonrpc": "2.0", "id": request.id,
            "result": {"transportId": "only-the-new-listener"},
        }))
        .await
        .unwrap();
        let stop = request_rx.recv().await.unwrap();
        assert_eq!(stop.method, "host.transports.stop");
        assert_eq!(
            stop.params,
            Some(json!({"transportId": "only-the-new-listener"}))
        );
        start.abort();
        assert!(start.await.unwrap_err().is_cancelled());
        peer.write(&json!({
            "jsonrpc": "2.0", "id": stop.id,
            "error": {"code": -32000, "message": "listener cleanup failed after caller drop"},
        }))
        .await
        .unwrap();
        let warning = warning_rx.recv().await.unwrap();
        assert!(
            warning.contains("Canceled listener cleanup failed"),
            "{warning}"
        );
        assert!(
            warning.contains("listener cleanup failed after caller drop"),
            "{warning}"
        );
        client.force_stop();
    })
    .await
    .expect("an admitted listener cleanup must report failure after its caller drops");
}
