#![cfg(test)]

use std::path::PathBuf;
use std::time::Duration;

use tokio_util::sync::CancellationToken;

use super::*;
use crate::jsonrpc::JsonRpcClient;

#[tokio::test]
async fn progress_completion_drains_both_queues_and_awaits_the_callback() {
    struct GatedHandler {
        reached: mpsc::UnboundedSender<String>,
        release: tokio::sync::Semaphore,
    }

    #[async_trait]
    impl SessionHandoffHandler for GatedHandler {
        async fn progress(&self, update: SessionHandoffProgressNotification) -> Result<()> {
            self.reached.send(update.callback_id.clone()).unwrap();
            if update.callback_id == "first" {
                self.release.acquire().await.unwrap().forget();
            }
            Ok(())
        }
    }

    let (transport, peer) = tokio::io::duplex(8192);
    let (read, write) = tokio::io::split(transport);
    let client = Client::from_streams(
        crate::ClientMode::CodingAgent,
        read,
        write,
        PathBuf::from("."),
    )
    .unwrap();
    let (read, write) = tokio::io::split(peer);
    let (notifications, _notifications) = mpsc::unbounded_channel();
    let (requests, mut received) = mpsc::unbounded_channel();
    let peer = JsonRpcClient::new(write, read, notifications, requests);
    let (reached, mut observed) = mpsc::unbounded_channel();
    let handler = Arc::new(GatedHandler {
        reached,
        release: tokio::sync::Semaphore::new(0),
    });
    client
        .register_session_handoff_handler(handler.clone())
        .unwrap();
    let response = client.call("ping", None);
    tokio::pin!(response);
    assert!(response.as_mut().now_or_never().is_none());
    let request = received.recv().await.unwrap();
    for id in ["first", "second"] {
        peer.write(&json!({
            "jsonrpc": "2.0", "method": "sessionHandoff.progress",
            "params": { "callbackId": id, "update": { "step": "load-session", "status": "complete" } }
        })).await.unwrap();
    }
    peer.write(&json!({"jsonrpc": "2.0", "id": request.id, "result": {}}))
        .await
        .unwrap();
    response.await.unwrap();
    assert_eq!(observed.recv().await.as_deref(), Some("first"));
    let drained = client.drain_session_handoff_progress();
    tokio::pin!(drained);
    assert!(
        drained.as_mut().now_or_never().is_none(),
        "completion overtook the active callback"
    );
    handler.release.add_permits(1);
    drained.await.unwrap();
    assert_eq!(observed.try_recv().unwrap(), "second");
    client.force_stop();
    peer.force_close();
}

struct Handler {
    reached: mpsc::UnboundedSender<String>,
    progress_dropped: CancellationToken,
    confirmation_dropped: CancellationToken,
}

#[async_trait]
impl SessionHandoffHandler for Handler {
    async fn progress(&self, update: SessionHandoffProgressNotification) -> Result<()> {
        let _dropped =
            (update.callback_id == "blocked").then(|| self.progress_dropped.clone().drop_guard());
        self.reached.send(update.callback_id.clone()).unwrap();
        if update.callback_id == "blocked" {
            std::future::pending::<()>().await;
        }
        Ok(())
    }

    async fn confirm(&self, request: SessionHandoffConfirmationRequest) -> Result<bool> {
        if request.callback_id == "pending" {
            let _dropped = self.confirmation_dropped.clone().drop_guard();
            self.reached.send(request.callback_id).unwrap();
            std::future::pending::<()>().await;
        }
        Ok(true)
    }
}

#[test]
fn ordered_progress_does_not_block_confirmation_or_retain_the_client() {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let (client, peer) = runtime.block_on(async {
        let (client_io, peer_io) = tokio::io::duplex(8192);
        let (read, write) = tokio::io::split(client_io);
        let client = Client::from_streams(
            crate::ClientMode::CodingAgent,
            read,
            write,
            PathBuf::from("."),
        )
        .unwrap();
        let (read, write) = tokio::io::split(peer_io);
        let (notifications, _notifications) = mpsc::unbounded_channel();
        let (requests, _requests) = mpsc::unbounded_channel();
        let peer = JsonRpcClient::new(write, read, notifications, requests);
        (client, peer)
    });
    let (reached, mut observed) = mpsc::unbounded_channel();
    let handler = Arc::new(Handler {
        reached,
        progress_dropped: CancellationToken::new(),
        confirmation_dropped: CancellationToken::new(),
    });
    client
        .register_session_handoff_handler(handler.clone())
        .unwrap();
    assert!(
        client
            .register_session_handoff_handler(handler.clone())
            .is_err()
    );
    runtime.block_on(async {
        tokio::time::timeout(Duration::from_secs(5), async {
        for id in ["first", "second", "blocked"] {
            peer.write(&json!({
                "jsonrpc": "2.0", "method": "sessionHandoff.progress",
                "params": { "callbackId": id, "update": { "step": "load-session", "status": "complete" } }
            })).await.unwrap();
        }
        for id in ["first", "second", "blocked"] {
            assert_eq!(observed.recv().await.as_deref(), Some(id));
        }
        let response = peer.send_request("sessionHandoff.confirm", Some(json!({
            "callbackId": "accepted", "localRepo": "local/repo", "remoteRepo": "remote/repo",
        }))).await.unwrap();
        assert_eq!(response.result, Some(json!({ "confirmed": true })));
        let pending = peer.begin_request_with_inline_callback("sessionHandoff.confirm", Some(json!({
            "callbackId": "pending", "localRepo": "local/repo", "remoteRepo": "remote/repo",
        })), None).unwrap();
        assert_eq!(observed.recv().await.as_deref(), Some("pending"));
        let owner = Arc::downgrade(&client.inner);
        drop(client);
        assert!(owner.upgrade().is_none());
        handler.progress_dropped.cancelled().await;
        handler.confirmation_dropped.cancelled().await;
        assert!(pending.await.is_err());
        peer.force_close();
        }).await.expect("handoff callbacks must settle when their client closes");
    });
}
