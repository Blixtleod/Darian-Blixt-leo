//! Subscription handles for observing session and lifecycle events.
//!
//! Returned by [`Session::subscribe`](crate::session::Session::subscribe) and
//! [`Client::subscribe_lifecycle`](crate::Client::subscribe_lifecycle).
//!
//! Each subscription is an opt-in **observer** of events that are also
//! delivered to the per-event handlers installed on the session config
//! (see [`crate::handler`]). Subscribers receive a clone of every event but
//! cannot influence permission decisions, tool results, or any other event
//! whose handler return value affects the runtime.
//!
//! # Async iteration
//!
//! The subscription types implement [`tokio_stream::Stream`], so consumers
//! can use adapter combinators from [`tokio_stream::StreamExt`] or
//! `futures::StreamExt` (filtering, mapping, batching, racing with
//! `tokio::select!`, etc.) without learning the SDK's internal channel
//! choice. A simple `while let Ok(event) = sub.recv().await { ... }` loop
//! also works for callers who don't need the [`Stream`](tokio_stream::Stream)
//! surface.
//!
//! # Resume bootstrap and lag policy
//!
//! The first subscription on a resumed session may begin with a lossless,
//! ordered bootstrap prefix. Once its owner catches up, delivery switches
//! atomically to the live stream. See
//! [`Session::subscribe`](crate::session::Session::subscribe) for the
//! unbounded retention, eager ownership, cleanup, and router limits.
//!
//! Each live session subscriber owns an unbounded queue and receives every
//! event in order; a slow subscriber does not block the producer or another
//! subscriber, and one that stops reading keeps its backlog in memory until it
//! is dropped. Only [`LifecycleSubscription`] still has a bounded buffer: when
//! it falls behind, the next call yields [`Lagged`](crate::subscription::Lagged)
//! with the number of skipped events.

use std::collections::VecDeque;
use std::fmt;
use std::future::Future;
use std::pin::Pin;
use std::sync::{Arc, Weak};
use std::task::{Context, Poll};

use parking_lot::Mutex;
use tokio::sync::broadcast::Receiver;
use tokio_stream::wrappers::BroadcastStream;
use tokio_stream::wrappers::errors::BroadcastStreamRecvError;
use tokio_stream::{Stream, StreamExt as _};
use tokio_util::sync::{CancellationToken, WaitForCancellationFutureOwned};

use crate::event_queue::{EventReceiver, EventSender, WeakEventSender};
use crate::types::{SessionEvent, SessionLifecycleEvent};
use crate::{Custom, Repr};

/// The subscription fell behind the producer.
///
/// Reports the number of events that were dropped from this subscriber's
/// queue because the consumer didn't keep up. The subscription continues
/// after this error, starting from the next live event — callers who care
/// about lag should match on it and decide whether to resync, re-fetch, or
/// log and continue.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Lagged(pub(crate) u64);

impl Lagged {
    /// Number of events skipped before this consumer could read them.
    pub fn skipped(&self) -> u64 {
        self.0
    }
}

impl fmt::Display for Lagged {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "subscription lagged behind by {} events", self.0)
    }
}

impl std::error::Error for Lagged {}

/// Error kind for subscription receive operations.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum RecvErrorKind {
    /// The producer is gone — the session has shut down or the client has
    /// stopped. No further events will be delivered.
    Closed,

    /// The subscriber fell behind. See [`Lagged`].
    Lagged(Lagged),
}

impl fmt::Display for RecvErrorKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            RecvErrorKind::Closed => write!(f, "subscription closed"),
            RecvErrorKind::Lagged(l) => write!(f, "{l}"),
        }
    }
}

/// Error returned by [`crate::subscription::EventSubscription::recv`] and
/// [`crate::subscription::LifecycleSubscription::recv`].
#[derive(Debug)]
pub struct RecvError {
    repr: Repr<RecvErrorKind>,
}

impl RecvError {
    /// The [`RecvErrorKind`] of this error.
    pub fn kind(&self) -> &RecvErrorKind {
        match &self.repr {
            Repr::Simple(k) | Repr::SimpleMessage(k, ..) | Repr::Custom(Custom { kind: k, .. }) => {
                k
            }
        }
    }
}

impl fmt::Display for RecvError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match &self.repr {
            Repr::Simple(k) => write!(f, "{k}"),
            Repr::SimpleMessage(_, m) => write!(f, "{m}"),
            Repr::Custom(Custom { error, .. }) => write!(f, "{error}"),
        }
    }
}

impl std::error::Error for RecvError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match &self.repr {
            Repr::Custom(Custom { error, .. }) => Some(&**error),
            _ => None,
        }
    }
}

impl From<RecvErrorKind> for RecvError {
    fn from(kind: RecvErrorKind) -> Self {
        Self {
            repr: Repr::Simple(kind),
        }
    }
}

impl From<Lagged> for RecvError {
    fn from(lagged: Lagged) -> Self {
        Self::from(RecvErrorKind::Lagged(lagged))
    }
}

enum ResumeBootstrapState {
    Unclaimed(VecDeque<Arc<SessionEvent>>),
    Claimed(VecDeque<Arc<SessionEvent>>),
    Disabled,
}

/// Publication, ownership, and the empty-queue handoff share one lock so
/// the bootstrap owner observes an exact prefix without gaps or duplicates.
pub(crate) struct ResumeBootstrap {
    state: Mutex<ResumeBootstrapState>,
    live: WeakEventSender,
}

/// Releases only unclaimed events when the publishing task exits or unwinds.
pub(crate) struct ResumeBootstrapCleanup(Arc<ResumeBootstrap>);

impl Drop for ResumeBootstrapCleanup {
    fn drop(&mut self) {
        self.0.release_unclaimed();
    }
}

impl ResumeBootstrap {
    pub(crate) fn new(event_tx: &EventSender) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(ResumeBootstrapState::Unclaimed(VecDeque::new())),
            live: event_tx.downgrade(),
        })
    }

    pub(crate) fn cleanup_guard(self: &Arc<Self>) -> ResumeBootstrapCleanup {
        ResumeBootstrapCleanup(self.clone())
    }

    pub(crate) fn publish(&self, event_tx: &EventSender, event: &Arc<SessionEvent>) {
        let mut state = self.state.lock();
        match &mut *state {
            ResumeBootstrapState::Unclaimed(events) | ResumeBootstrapState::Claimed(events) => {
                events.push_back(event.clone());
            }
            ResumeBootstrapState::Disabled => {}
        }
        // Snapshot under the handoff lock, but wake observers only after
        // releasing it: a waker may synchronously subscribe again.
        let queues = event_tx.subscribers();
        drop(state);
        let _ = EventSender::send_to(queues, event);
    }

    pub(crate) fn subscribe(self: &Arc<Self>, event_tx: &EventSender) -> EventSubscription {
        let mut state = self.state.lock();
        match &mut *state {
            ResumeBootstrapState::Unclaimed(events) => {
                let events = std::mem::take(events);
                *state = ResumeBootstrapState::Claimed(events);
                EventSubscription::from_state(SubscriptionState {
                    inner: None,
                    bootstrap: Some(self.clone()),
                })
            }
            ResumeBootstrapState::Claimed(_) | ResumeBootstrapState::Disabled => {
                EventSubscription::new(event_tx.subscribe())
            }
        }
    }

    fn pop(&self, live: &mut Option<EventReceiver>) -> Option<Arc<SessionEvent>> {
        let mut state = self.state.lock();
        let ResumeBootstrapState::Claimed(events) = &mut *state else {
            return None;
        };
        if let Some(event) = events.pop_front() {
            return Some(event);
        }
        // Subscribe under the publication lock, never replaying the live
        // copy of an event already delivered from the bootstrap queue.
        let sender = self.live.upgrade();
        *live = sender.as_ref().map(EventSender::subscribe);
        *state = ResumeBootstrapState::Disabled;
        // The last sender can wake receivers when dropped, too.
        drop(state);
        drop(sender);
        None
    }

    pub(crate) fn release_unclaimed(&self) {
        let mut state = self.state.lock();
        if matches!(*state, ResumeBootstrapState::Unclaimed(_)) {
            *state = ResumeBootstrapState::Disabled;
        }
    }

    fn abandon(&self) {
        let mut state = self.state.lock();
        if matches!(*state, ResumeBootstrapState::Claimed(_)) {
            *state = ResumeBootstrapState::Disabled;
        }
    }
}

/// Subscription to runtime events for a single
/// [`Session`](crate::session::Session).
///
/// Created by [`Session::subscribe`](crate::session::Session::subscribe).
/// Implements [`Stream`] yielding `Result<SessionEvent, Lagged>`.
/// Drop the value to unsubscribe; there is no separate cancel handle.
/// A resume bootstrap is claimed at construction, not on the first poll.
/// Dropping its owner discards any unread bootstrap events.
#[must_use = "dropping the subscription unsubscribes and discards any owned resume bootstrap backlog"]
pub struct EventSubscription {
    state: Arc<SubscriptionSlot>,
    force_stop: Option<ForceStop>,
}

struct ForceStop {
    token: CancellationToken,
    cancelled: Pin<Box<WaitForCancellationFutureOwned>>,
}

struct SubscriptionState {
    inner: Option<EventReceiver>,
    bootstrap: Option<Arc<ResumeBootstrap>>,
}

type SubscriptionSlot = Mutex<Option<SubscriptionState>>;

/// Client-owned weak registrations also cover subscriptions retained after
/// their session's event loop exits. Force-stop releases them without polling.
#[derive(Default)]
pub(crate) struct SubscriptionRegistry {
    subscriptions: Mutex<Vec<Weak<SubscriptionSlot>>>,
}

impl SubscriptionRegistry {
    pub(crate) fn clear(&self) {
        let subscriptions = std::mem::take(&mut *self.subscriptions.lock());
        for subscription in subscriptions {
            if let Some(subscription) = subscription.upgrade() {
                let state = subscription.lock().take();
                drop(state);
            }
        }
    }
}

impl EventSubscription {
    pub(crate) fn closed() -> Self {
        Self {
            state: Arc::new(Mutex::new(None)),
            force_stop: None,
        }
    }

    pub(crate) fn new(rx: EventReceiver) -> Self {
        Self::from_state(SubscriptionState {
            inner: Some(rx),
            bootstrap: None,
        })
    }

    fn from_state(state: SubscriptionState) -> Self {
        Self {
            state: Arc::new(Mutex::new(Some(state))),
            force_stop: None,
        }
    }

    pub(crate) fn with_force_stop(
        mut self,
        token: CancellationToken,
        registry: &SubscriptionRegistry,
    ) -> Self {
        {
            let mut subscriptions = registry.subscriptions.lock();
            subscriptions.retain(|subscription| subscription.strong_count() != 0);
            subscriptions.push(Arc::downgrade(&self.state));
        }
        // Cancellation precedes registry cleanup, including when registration
        // races force-stop or a prepared handle subscribes after it.
        if token.is_cancelled() {
            let state = self.state.lock().take();
            drop(state);
        }
        self.force_stop = Some(ForceStop {
            cancelled: Box::pin(token.clone().cancelled_owned()),
            token,
        });
        self
    }

    /// Receive the next event.
    ///
    /// Returns:
    ///
    /// - `Ok(event)` for the next delivered event.
    /// - [`RecvErrorKind::Closed`] once the producer is gone and any retained
    ///   events have been drained, or immediately after client force-stop.
    ///   Force-stop discards unread live and resume-bootstrap events.
    ///
    /// # Cancel safety
    ///
    /// **Cancel-safe.** Bootstrap events are removed before the future's
    /// first suspension point. Once live delivery begins, an event leaves the
    /// subscriber's queue only on the poll that returns it.
    pub async fn recv(&mut self) -> Result<SessionEvent, RecvError> {
        match self.next().await {
            Some(Ok(event)) => Ok(event),
            Some(Err(lagged)) => Err(lagged.into()),
            None => Err(RecvErrorKind::Closed.into()),
        }
    }
}

impl Stream for EventSubscription {
    type Item = Result<SessionEvent, Lagged>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        if self.force_stop.as_mut().is_some_and(|force_stop| {
            force_stop.token.is_cancelled() || force_stop.cancelled.as_mut().poll(cx).is_ready()
        }) {
            let state = self.state.lock().take();
            drop(state);
            return Poll::Ready(None);
        }
        // Poll without our mutex: Tokio may invoke the caller's waker
        // synchronously, including when its cooperative budget is exhausted.
        let Some(mut state) = self.state.lock().take() else {
            return Poll::Ready(None);
        };
        let result = state.poll_next(cx);
        let mut slot = self.state.lock();
        if self
            .force_stop
            .as_ref()
            .is_some_and(|force_stop| force_stop.token.is_cancelled())
        {
            drop(slot);
            drop(state);
            return Poll::Ready(None);
        }
        *slot = Some(state);
        result
    }
}

impl SubscriptionState {
    fn poll_next(&mut self, cx: &mut Context<'_>) -> Poll<Option<Result<SessionEvent, Lagged>>> {
        let event = self
            .bootstrap
            .as_ref()
            .and_then(|bootstrap| bootstrap.pop(&mut self.inner));
        if let Some(event) = event {
            return Poll::Ready(Some(Ok(Arc::unwrap_or_clone(event))));
        }
        self.bootstrap = None;
        let Some(inner) = self.inner.as_mut() else {
            return Poll::Ready(None);
        };
        inner
            .poll_recv(cx)
            .map(|event| event.map(|event| Ok(Arc::unwrap_or_clone(event))))
    }
}

impl Drop for SubscriptionState {
    fn drop(&mut self) {
        if let Some(bootstrap) = &self.bootstrap {
            bootstrap.abandon();
        }
    }
}

/// Subscription to lifecycle events on a [`Client`](crate::Client).
///
/// Created by [`Client::subscribe_lifecycle`](crate::Client::subscribe_lifecycle).
/// Implements [`Stream`] yielding `Result<SessionLifecycleEvent, Lagged>`.
/// Drop the value to unsubscribe; there is no separate cancel handle.
#[must_use = "dropping the subscription unsubscribes"]
pub struct LifecycleSubscription {
    inner: Option<BroadcastStream<SessionLifecycleEvent>>,
}

impl LifecycleSubscription {
    pub(crate) fn new(rx: Option<Receiver<SessionLifecycleEvent>>) -> Self {
        Self {
            inner: rx.map(BroadcastStream::new),
        }
    }

    /// Receive the next event.
    ///
    /// Returns:
    ///
    /// - `Ok(event)` for the next delivered event.
    /// - [`RecvErrorKind::Lagged`] if the subscriber fell behind; call again
    ///   to continue from the next available event.
    /// - [`RecvErrorKind::Closed`] once the producer is gone and all buffered
    ///   events have been drained.
    ///
    /// # Cancel safety
    ///
    /// **Cancel-safe.** Wraps a `tokio::sync::broadcast::Receiver` via
    /// `BroadcastStream`; both are cancel-safe by design. Dropping the future
    /// before completion leaves buffered events available for the next call.
    pub async fn recv(&mut self) -> Result<SessionLifecycleEvent, RecvError> {
        match self.next().await {
            Some(Ok(event)) => Ok(event),
            Some(Err(lagged)) => Err(lagged.into()),
            None => Err(RecvErrorKind::Closed.into()),
        }
    }
}

impl Stream for LifecycleSubscription {
    type Item = Result<SessionLifecycleEvent, Lagged>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let Some(inner) = self.inner.as_mut() else {
            return Poll::Ready(None);
        };
        match Pin::new(inner).poll_next(cx) {
            Poll::Ready(Some(Ok(event))) => Poll::Ready(Some(Ok(event))),
            Poll::Ready(Some(Err(BroadcastStreamRecvError::Lagged(n)))) => {
                Poll::Ready(Some(Err(Lagged(n))))
            }
            Poll::Ready(None) => Poll::Ready(None),
            Poll::Pending => Poll::Pending,
        }
    }
}

#[cfg(test)]
mod tests;

#[cfg(any(test, feature = "test-support"))]
mod test_support;
