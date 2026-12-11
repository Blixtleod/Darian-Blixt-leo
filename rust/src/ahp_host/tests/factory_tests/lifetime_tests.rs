#![cfg(test)]

use super::*;

// Blocking-worker scheduling is not a release-callback latency contract.
// Bound each complete scenario, not the individual deliveries it observes.
const HANG_BACKSTOP: Duration = Duration::from_secs(60);

#[test]
fn runtime_shutdown_cannot_lose_retained_session_release() {
    for drop_order in ["after-shutdown", "queued-cleanup", "pending-cleanup"] {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .unwrap();
        let (client, peer, original, mut released) = runtime.block_on(async {
            let (client, mut peer) = fixture();
            let (options, mut created, released) = factory_options();
            let host = start_factory(&client, &mut peer, options).await;
            peer.materialize(&host.host_id, "owned", json!({"sessionId":"owned"}))
                .await;
            peer.created().await;
            assert!(peer.request().await.get("result").is_some());
            let original = receive(&mut created).await;
            drop(host);
            let client = if drop_order == "after-shutdown" {
                Some(client)
            } else {
                drop(client);
                if drop_order == "pending-cleanup" {
                    assert_eq!(peer.request().await["method"], "host.dispose");
                }
                None
            };
            (client, peer, original, released)
        });
        assert!(released.try_recv().is_err());
        drop(runtime);
        drop(client);
        assert!(Arc::ptr_eq(&original, &released.try_recv().unwrap()));
        assert!(matches!(
            released.try_recv(),
            Err(mpsc::error::TryRecvError::Disconnected)
        ));
        drop(peer);
    }
}

#[tokio::test]
async fn dropping_all_external_owners_reclaims_successful_handoff() {
    let mut step = "starting the host";
    let outcome = timeout(HANG_BACKSTOP, async {
        let (client, mut peer) = fixture();
        let owner = Arc::downgrade(&client.inner);
        let retention = client.inner.ahp_host_sessions.clone();
        let (options, mut created, mut released) = factory_options();
        let host = start_factory(&client, &mut peer, options).await;
        step = "creating the owned session";
        peer.materialize(&host.host_id, "owned", json!({"sessionId":"owned"}))
            .await;
        peer.created().await;
        assert!(peer.request().await.get("result").is_some());
        let original = created.recv().await.unwrap();
        let session = Arc::downgrade(&original);
        drop(original);
        drop(created);
        drop(host);
        drop(client);
        assert!(
            retention.upgrade().is_none(),
            "retention root must not be owned by its sessions"
        );
        step = "receiving host.dispose after owner drop";
        let cleanup = peer.request().await;
        assert_eq!(cleanup["method"], "host.dispose");
        peer.respond(&cleanup, json!({})).await;
        step = "receiving the released original after host.dispose";
        let original = released.recv().await.unwrap();
        assert!(Arc::ptr_eq(&original, &session.upgrade().unwrap()));
        drop(original);
        step = "closing the release callback channel";
        assert!(released.recv().await.is_none());
        step = "closing the transport after the last session drops";
        assert_eq!(
            peer.read.read_u8().await.unwrap_err().kind(),
            std::io::ErrorKind::UnexpectedEof
        );
        assert!(owner.upgrade().is_none(), "owner must be reclaimed");
        assert!(session.upgrade().is_none(), "session must be reclaimed");
    })
    .await;
    outcome.unwrap_or_else(|_| panic!("external-owner cleanup scenario hung while {step}"));
}

#[tokio::test]
async fn app_retained_session_outlives_owner_dropped_on_plain_thread() {
    let mut step = "starting the host";
    let outcome = timeout(HANG_BACKSTOP, async {
        let (client, mut peer) = fixture();
        let owner = Arc::downgrade(&client.inner);
        let (options, mut created, mut released) = factory_options();
        let host = start_factory(&client, &mut peer, options).await;
        step = "creating the app-owned session";
        peer.materialize(&host.host_id, "app-owned", json!({"sessionId":"app-owned"}))
            .await;
        peer.created().await;
        assert!(peer.request().await.get("result").is_some());
        let original = created.recv().await.unwrap();
        drop(created);
        drop(host);
        std::thread::spawn(move || drop(client)).join().unwrap();
        assert!(
            released.try_recv().is_err(),
            "release must wait for host disposal"
        );
        step = "receiving host.dispose after owner drop";
        let cleanup = peer.request().await;
        assert_eq!(cleanup["method"], "host.dispose");
        peer.respond(&cleanup, json!({})).await;
        step = "receiving the released original after host.dispose";
        assert!(Arc::ptr_eq(&original, &released.recv().await.unwrap()));
        assert!(
            owner.upgrade().is_some(),
            "app session must keep its connection alive"
        );
        step = "reading events through the retained session";
        let session = original.clone();
        let events = tokio::spawn(async move { session.get_events().await });
        let request = peer.request().await;
        assert_eq!(request["method"], "session.getMessages");
        peer.respond(&request, json!({"events":[]})).await;
        events.await.unwrap().unwrap();
        step = "closing the release callback channel";
        assert!(released.recv().await.is_none());
        step = "retiring the connection after the last app session drops";
        drop(original);
        while owner.upgrade().is_some() {
            tokio::task::yield_now().await;
        }
    })
    .await;
    outcome.unwrap_or_else(|_| panic!("app-retained session lifetime scenario hung while {step}"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn blocked_release_callback_cannot_lose_another_release_behind_notification_flood() {
    let mut step = "starting the host";
    let outcome = timeout(HANG_BACKSTOP, async {
        let (client, mut peer) = fixture();
        let (created_tx, mut created) = mpsc::unbounded_channel();
        let (released_tx, mut released) = mpsc::unbounded_channel();
        let (blocked_tx, mut blocked) = mpsc::unbounded_channel();
        let (unblock, gate) = std::sync::mpsc::channel::<()>();
        let gate = std::sync::Mutex::new(gate);
        let options = local_options()
            .with_create_session(move |request: AhpSessionRequest, client: Client| {
                let created_tx = created_tx.clone();
                async move {
                    let session = Arc::new(client.create_session(request.config).await?);
                    created_tx
                        .send((session.clone(), request.cancellation_token))
                        .unwrap();
                    Ok(session)
                }
            })
            .with_on_session_released(move |session| {
                if session.id().as_str() == "blocked" {
                    let _ = blocked_tx.send(());
                    // Dropping the sender also unblocks teardown after a failed assertion.
                    let _ = gate.lock().unwrap().recv();
                }
                let _ = released_tx.send(session);
            });
        let host = start_factory(&client, &mut peer, options).await;
        step = "creating the two sessions";
        for id in ["blocked", "following"] {
            peer.materialize(&host.host_id, id, json!({"sessionId":id}))
                .await;
            peer.created().await;
            assert!(peer.request().await.get("result").is_some());
        }
        let (first, first_cancelled) = created.recv().await.unwrap();
        let (second, second_cancelled) = created.recv().await.unwrap();
        step = "entering the blocked release callback";
        peer.release(&host.host_id, "blocked").await;
        blocked.recv().await.unwrap();
        assert!(first_cancelled.is_cancelled());
        step = "sending the unrelated notification flood";
        for n in 0..2048 {
            peer.send(json!({"jsonrpc":"2.0", "method":"unrelated", "params":{"n":n}}))
                .await;
        }
        step = "cancelling the following handoff";
        peer.release(&host.host_id, "following").await;
        second_cancelled.cancelled().await;
        step = "releasing the following session while the first callback is blocked";
        assert!(Arc::ptr_eq(&second, &released.recv().await.unwrap()));
        step = "completing the blocked release callback";
        unblock.send(()).unwrap();
        assert!(Arc::ptr_eq(&first, &released.recv().await.unwrap()));
        step = "closing the release callback channel after duplicate releases";
        peer.release(&host.host_id, "blocked").await;
        peer.release(&host.host_id, "following").await;
        client.force_stop();
        assert!(released.recv().await.is_none());
    })
    .await;
    outcome.unwrap_or_else(|_| panic!("independent release callbacks scenario hung while {step}"));
}
