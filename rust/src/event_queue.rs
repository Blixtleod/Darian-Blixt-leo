//! Per-subscriber event queues for a session.
//!
//! Every subscriber owns an unbounded [`tokio::sync::mpsc`] queue, and the
//! sender shares each event with every live queue. Enqueueing never awaits a
//! consumer or calls its event handlers, a subscriber keeps every event in
//! wire order, and one slow subscriber cannot hold back another or the
//! session's event loop.
//!
//! A subscriber that never reads retains its backlog without limit, so
//! sustained overload costs memory instead of events. Dropping the receiver
//! releases its queue; dropping every sender closes the queues after their
//! backlog has been read.

use std::sync::{Arc, Weak};

use parking_lot::Mutex;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};

use crate::types::SessionEvent;

/// A send found no live subscriber.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct NoReceivers;

#[derive(Default)]
struct Subscribers {
    queues: Mutex<Vec<UnboundedSender<Arc<SessionEvent>>>>,
}

/// The producing side of a session's event queues.
///
/// Clones share the same subscribers; the queues close once every clone is
/// dropped. Only the session's single event loop publishes events, so sending
/// outside the registry lock preserves FIFO order without waking under a lock.
#[derive(Clone)]
pub(crate) struct EventSender {
    shared: Arc<Subscribers>,
}

/// A sender that does not keep the queues open.
#[derive(Clone)]
pub(crate) struct WeakEventSender {
    shared: Weak<Subscribers>,
}

/// One subscriber's queue.
pub(crate) type EventReceiver = UnboundedReceiver<Arc<SessionEvent>>;

/// A sender with one subscriber already attached.
#[cfg(test)]
pub(crate) fn channel() -> (EventSender, EventReceiver) {
    let sender = EventSender::new();
    let receiver = sender.subscribe();
    (sender, receiver)
}

impl EventSender {
    pub(crate) fn new() -> Self {
        Self {
            shared: Arc::new(Subscribers::default()),
        }
    }

    /// Share `event` with every live subscriber's queue, in call order, and
    /// return how many received it.
    pub(crate) fn send(&self, event: &Arc<SessionEvent>) -> Result<usize, NoReceivers> {
        Self::send_to(self.subscribers(), event)
    }

    pub(crate) fn subscribers(&self) -> Vec<UnboundedSender<Arc<SessionEvent>>> {
        let mut queues = self.shared.queues.lock();
        queues.retain(|queue| !queue.is_closed());
        queues.clone()
    }

    pub(crate) fn send_to(
        queues: Vec<UnboundedSender<Arc<SessionEvent>>>,
        event: &Arc<SessionEvent>,
    ) -> Result<usize, NoReceivers> {
        let delivered = queues
            .iter()
            .filter(|queue| queue.send(event.clone()).is_ok())
            .count();
        match delivered {
            0 => Err(NoReceivers),
            delivered => Ok(delivered),
        }
    }

    /// Attach a subscriber that receives every event sent from now on.
    pub(crate) fn subscribe(&self) -> EventReceiver {
        let (queue_tx, queue) = unbounded_channel();
        let mut queues = self.shared.queues.lock();
        queues.retain(|queue| !queue.is_closed());
        queues.push(queue_tx);
        queue
    }

    pub(crate) fn receiver_count(&self) -> usize {
        let mut queues = self.shared.queues.lock();
        queues.retain(|queue| !queue.is_closed());
        queues.len()
    }

    #[cfg(test)]
    pub(crate) fn strong_count(&self) -> usize {
        Arc::strong_count(&self.shared)
    }

    pub(crate) fn downgrade(&self) -> WeakEventSender {
        WeakEventSender {
            shared: Arc::downgrade(&self.shared),
        }
    }
}

impl WeakEventSender {
    pub(crate) fn upgrade(&self) -> Option<EventSender> {
        self.shared.upgrade().map(|shared| EventSender { shared })
    }
}

#[cfg(test)]
mod tests;
