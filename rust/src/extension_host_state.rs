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
use crate::rpc::AuthIdentity;

/// Fans one connection's notifications out to independent, ordered queues.
pub(crate) struct Notifications<T> {
    state: Mutex<State<T>>,
}

impl<T> Default for Notifications<T> {
    fn default() -> Self {
        Self {
            state: Mutex::new(State {
                next_id: 0,
                subscribers: HashMap::new(),
                latest: None,
            }),
        }
    }
}

struct State<T> {
    next_id: u64,
    subscribers: HashMap<u64, mpsc::UnboundedSender<T>>,
    latest: Option<T>,
}

impl<T: Clone> Notifications<T> {
    /// With `replay`, the subscription first receives the latest published value.
    fn subscribe(self: &Arc<Self>, closed: CancellationToken, replay: bool) -> Receiver<T> {
        let (sender, receiver) = mpsc::unbounded_channel();
        let mut state = self.state.lock();
        if replay && let Some(latest) = &state.latest {
            let _ = sender.send(latest.clone());
        }
        let id = state.next_id;
        state.next_id += 1;
        state.subscribers.insert(id, sender);
        Receiver {
            id,
            owner: Arc::downgrade(self),
            receiver: Some(receiver),
            closed: Box::pin(closed.cancelled_owned()),
        }
    }

    pub(crate) fn publish(&self, value: T) {
        let mut state = self.state.lock();
        for subscriber in state.subscribers.values() {
            let _ = subscriber.send(value.clone());
        }
        state.latest = Some(value);
    }

    pub(crate) fn close(&self) {
        self.state.lock().subscribers.clear();
    }
}

impl Notifications<SessionId> {
    pub(crate) fn subscribe_extension_host_state(
        self: &Arc<Self>,
        closed: CancellationToken,
    ) -> ExtensionHostStateSubscription {
        ExtensionHostStateSubscription(self.subscribe(closed, false))
    }
}

/// One `account.authChanged` report. Both fields are `None` when no account is
/// signed in. Never carries a token.
#[doc(hidden)]
#[derive(Debug, Clone)]
#[non_exhaustive]
pub struct AuthChange {
    /// The credential-free `authInfo` that `account.getCurrentAuth` returns.
    pub auth_info: Option<AuthIdentity>,
    /// The account's selection ID, as `account.getAllUsers` returns it.
    pub selection_id: Option<String>,
}

impl Notifications<AuthChange> {
    pub(crate) fn subscribe_auth_changes(
        self: &Arc<Self>,
        closed: CancellationToken,
    ) -> AuthChangeSubscription {
        AuthChangeSubscription(self.subscribe(closed, true))
    }
}

struct Receiver<T> {
    id: u64,
    owner: Weak<Notifications<T>>,
    receiver: Option<mpsc::UnboundedReceiver<T>>,
    closed: Pin<Box<WaitForCancellationFutureOwned>>,
}

impl<T> Receiver<T> {
    fn poll_next(&mut self, cx: &mut Context<'_>) -> Poll<Option<T>> {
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

impl<T> Drop for Receiver<T> {
    fn drop(&mut self) {
        if let Some(owner) = self.owner.upgrade() {
            owner.state.lock().subscribers.remove(&self.id);
        }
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
pub struct ExtensionHostStateSubscription(Receiver<SessionId>);

impl ExtensionHostStateSubscription {
    /// Receives the next changed session ID.
    ///
    /// Returns `None` when the connection closes. Closure discards unread events.
    /// This operation is cancel-safe: dropping the receive future does not
    /// consume the next notification.
    pub async fn recv(&mut self) -> Option<SessionId> {
        std::future::poll_fn(|cx| self.0.poll_next(cx)).await
    }
}

impl Stream for ExtensionHostStateSubscription {
    type Item = SessionId;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        self.0.poll_next(cx)
    }
}

/// Ordered changes to this connection's signed-in account.
///
/// Created by [`crate::Client::subscribe_auth_changes`].
/// The first item is the latest auth state that the client received, if any.
/// Each item is an [`AuthChange`]; its fields are `None` when no account is
/// signed in. Items never carry a token.
/// Each subscription has an unbounded queue; consume it promptly or drop it.
/// Dropping the subscription releases its queue and removes its registration.
#[doc(hidden)]
#[must_use = "dropping the subscription unsubscribes"]
pub struct AuthChangeSubscription(Receiver<AuthChange>);

impl AuthChangeSubscription {
    /// Receives the next auth state.
    ///
    /// Returns `None` when the connection closes. Closure discards unread events.
    /// This operation is cancel-safe: dropping the receive future does not
    /// consume the next notification.
    pub async fn recv(&mut self) -> Option<AuthChange> {
        std::future::poll_fn(|cx| self.0.poll_next(cx)).await
    }
}

impl Stream for AuthChangeSubscription {
    type Item = AuthChange;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        self.0.poll_next(cx)
    }
}
