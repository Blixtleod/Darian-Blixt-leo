// Copyright (c) Microsoft Corporation. All rights reserved.

use std::collections::HashMap;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Weak};
use std::task::{Context, Poll};

use parking_lot::Mutex;
use tokio::sync::mpsc;
use tokio_stream::Stream;
use tokio_util::sync::{CancellationToken, WaitForCancellationFutureOwned};

use crate::SessionId;

#[derive(Default)]
pub(crate) struct Notifications {
    state: Mutex<State>,
}

#[derive(Default)]
struct State {
    next_id: u64,
    subscribers: HashMap<u64, mpsc::UnboundedSender<SessionId>>,
}

impl Notifications {
    pub(crate) fn subscribe(
        self: &Arc<Self>,
        closed: CancellationToken,
    ) -> ExtensionHostStateSubscription {
        let (sender, receiver) = mpsc::unbounded_channel();
        let mut state = self.state.lock();
        let id = state.next_id;
        state.next_id += 1;
        state.subscribers.insert(id, sender);
        ExtensionHostStateSubscription {
            id,
            owner: Arc::downgrade(self),
            receiver: Some(receiver),
            closed: Box::pin(closed.cancelled_owned()),
        }
    }

    pub(crate) fn publish(&self, session_id: SessionId) {
        for subscriber in self.state.lock().subscribers.values() {
            let _ = subscriber.send(session_id.clone());
        }
    }

    pub(crate) fn close(&self) {
        self.state.lock().subscribers.clear();
    }
}

/// Ordered extension-state notifications for the original runtime controller.
///
/// Created by [`crate::Client::subscribe_extension_host_state`].
/// Each item identifies a session whose canonical extension state changed.
/// Each subscription has an unbounded queue; consume it promptly or drop it.
/// Slow observers do not block SDK responses or other observers.
/// Dropping the subscription releases its queue and removes its registration.
#[must_use = "dropping the subscription unsubscribes"]
pub struct ExtensionHostStateSubscription {
    id: u64,
    owner: Weak<Notifications>,
    receiver: Option<mpsc::UnboundedReceiver<SessionId>>,
    closed: Pin<Box<WaitForCancellationFutureOwned>>,
}

impl ExtensionHostStateSubscription {
    /// Receives the next changed session ID.
    ///
    /// Returns `None` when the connection closes. Closure discards unread events.
    /// This operation is cancel-safe: dropping the receive future does not
    /// consume the next notification.
    pub async fn recv(&mut self) -> Option<SessionId> {
        std::future::poll_fn(|cx| Pin::new(&mut *self).poll_next(cx)).await
    }
}

impl Stream for ExtensionHostStateSubscription {
    type Item = SessionId;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.closed.as_mut().poll(cx).is_ready() {
            self.receiver = None;
            return Poll::Ready(None);
        }
        match self.receiver.as_mut() {
            Some(receiver) => receiver.poll_recv(cx),
            None => Poll::Ready(None),
        }
    }
}

impl Drop for ExtensionHostStateSubscription {
    fn drop(&mut self) {
        if let Some(owner) = self.owner.upgrade() {
            owner.state.lock().subscribers.remove(&self.id);
        }
    }
}
