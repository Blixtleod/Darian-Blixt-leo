//! Canvas declarations, provider callbacks, and host-side canvas RPC types.
//!
//! <div class="warning">
//!
//! **Experimental.** Canvas types are part of an experimental wire-protocol surface
//! and may change or be removed in future SDK or CLI releases.
//!
//! </div>

use std::sync::Arc;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio_util::sync::CancellationToken;

use crate::Client;
use crate::generated::api_types::{CanvasAction, CanvasHostContext};
use crate::types::{SessionEvent, SessionId};

/// JSON Schema object used for canvas inputs and canvas-scoped tools.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
pub type CanvasJsonSchema = serde_json::Map<String, Value>;

/// Declarative metadata for a single canvas, sent over the wire on
/// `session.create` / `session.resume`.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
#[non_exhaustive]
pub struct CanvasDeclaration {
    /// Canvas identifier, unique within the declaring connection.
    pub id: String,
    /// Human-readable name shown in host UI and canvas pickers.
    pub display_name: String,
    /// Short, single-sentence description shown to the agent in canvas catalogs.
    pub description: String,
    /// JSON Schema for the `input` payload accepted by `canvas.open`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input_schema: Option<Value>,
    /// Agent-callable actions this canvas exposes.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub actions: Option<Vec<CanvasAction>>,
}

impl CanvasDeclaration {
    /// Construct a canvas declaration with the required fields set.
    pub fn new(
        id: impl Into<String>,
        display_name: impl Into<String>,
        description: impl Into<String>,
    ) -> Self {
        Self {
            id: id.into(),
            display_name: display_name.into(),
            description: description.into(),
            input_schema: None,
            actions: None,
        }
    }

    /// Set the description surfaced in discovery and agent context.
    pub fn with_description(mut self, description: impl Into<String>) -> Self {
        self.description = description.into();
        self
    }
}

/// Structured error returned from canvas handlers.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CanvasError {
    /// Machine-readable error code.
    pub code: String,
    /// Human-readable message.
    pub message: String,
}

impl std::fmt::Display for CanvasError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}: {}", self.code, self.message)
    }
}

impl std::error::Error for CanvasError {}

impl CanvasError {
    /// Construct a new error envelope with the given code and message.
    pub fn new(code: impl Into<String>, message: impl Into<String>) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
        }
    }

    /// Default error returned when a custom action has no handler.
    pub fn no_handler() -> Self {
        Self::new(
            "canvas_action_no_handler",
            "No handler implemented for this canvas action",
        )
    }
}

/// Result alias for canvas handler methods.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
pub type CanvasResult<T> = Result<T, CanvasError>;

/// Narrow, cloneable live session handle passed to [`CanvasHandler`] callbacks.
///
/// Available even during rehydration before
/// [`Client::resume_session`](crate::Client::resume_session) returns the owned
/// [`Session`](crate::session::Session) value. Prefer using this handle over
/// storing a `Session` in external state filled after `resume_session` returns.
///
/// This type is intentionally minimal — it provides the session identity
/// ([`id`](Self::id)), typed session RPCs ([`rpc`](Self::rpc)), live event
/// subscriptions ([`subscribe`](Self::subscribe)), and shutdown notification
/// ([`cancellation_token`](Self::cancellation_token)) rather than mirroring the
/// full [`Session`](crate::session::Session) API. Rust hosts that need the full
/// `Session` surface should use the `Session` returned by `create_session` /
/// `resume_session`.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Clone)]
pub struct CanvasSession {
    id: SessionId,
    client: Client,
    shutdown: CancellationToken,
    event_tx: tokio::sync::broadcast::WeakSender<Arc<SessionEvent>>,
}

impl std::fmt::Debug for CanvasSession {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CanvasSession")
            .field("id", &self.id)
            .finish_non_exhaustive()
    }
}

impl crate::session::SessionRpcTarget for CanvasSession {
    fn id(&self) -> &SessionId {
        &self.id
    }

    fn client(&self) -> &Client {
        &self.client
    }
}

impl CanvasSession {
    pub(crate) fn new(
        id: SessionId,
        client: Client,
        shutdown: CancellationToken,
        event_tx: tokio::sync::broadcast::WeakSender<Arc<SessionEvent>>,
    ) -> Self {
        Self {
            id,
            client,
            shutdown,
            event_tx,
        }
    }

    /// Session ID assigned by the CLI.
    pub fn id(&self) -> &SessionId {
        &self.id
    }

    /// Underlying [`Client`] handle for issuing client or session RPCs.
    pub fn client(&self) -> &Client {
        &self.client
    }

    /// Typed session-scoped JSON-RPC namespace (`session.*`).
    pub fn rpc(&self) -> crate::generated::rpc::SessionRpc<'_> {
        crate::generated::rpc::SessionRpc { session: self }
    }

    /// Child [`CancellationToken`] that fires when this session shuts down.
    pub fn cancellation_token(&self) -> CancellationToken {
        self.shutdown.child_token()
    }

    /// Subscribe to live events emitted for this session.
    ///
    /// Subscribes directly to the live broadcast channel without claiming the
    /// session owner's one-shot resume bootstrap queue.
    pub fn subscribe(&self) -> crate::subscription::EventSubscription {
        let connection_closed = self.client.inner.rpc.connection_closed_token();
        if self.shutdown.is_cancelled() || connection_closed.is_cancelled() {
            return crate::subscription::EventSubscription::closed();
        }
        let Some(event_tx) = self.event_tx.upgrade() else {
            return crate::subscription::EventSubscription::closed();
        };
        crate::subscription::EventSubscription::new(event_tx.subscribe())
            .with_force_stop(self.client.inner.force_stop_requested.clone())
    }
}

/// Context passed to [`CanvasHandler::on_open`].
///
/// Provides [`session`](Self::session) as the guaranteed live session handle
/// during rehydration and live calls, and hoists
/// [`working_directory`](Self::working_directory) to the top level.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Clone, Debug)]
pub struct CanvasOpenContext {
    /// Target session identifier.
    pub session_id: SessionId,
    /// Owning provider identifier.
    pub extension_id: String,
    /// Provider-local canvas identifier.
    pub canvas_id: String,
    /// Stable caller-supplied canvas instance identifier.
    pub instance_id: String,
    /// Canvas open input.
    pub input: Option<Value>,
    /// Host context supplied by the runtime.
    pub host: Option<CanvasHostContext>,
    /// Session working directory supplied by the runtime.
    pub working_directory: Option<String>,
    /// Guaranteed live session handle for this canvas callback.
    pub session: CanvasSession,
}

/// Context passed to [`CanvasHandler::on_close`].
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Clone, Debug)]
pub struct CanvasCloseContext {
    /// Target session identifier.
    pub session_id: SessionId,
    /// Owning provider identifier.
    pub extension_id: String,
    /// Provider-local canvas identifier.
    pub canvas_id: String,
    /// Canvas instance identifier.
    pub instance_id: String,
    /// Host context supplied by the runtime.
    pub host: Option<CanvasHostContext>,
    /// Session working directory supplied by the runtime.
    pub working_directory: Option<String>,
    /// Guaranteed live session handle for this canvas callback.
    pub session: CanvasSession,
}

/// Context passed to [`CanvasHandler::on_action`].
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
#[derive(Clone, Debug)]
pub struct CanvasActionContext {
    /// Target session identifier.
    pub session_id: SessionId,
    /// Owning provider identifier.
    pub extension_id: String,
    /// Provider-local canvas identifier.
    pub canvas_id: String,
    /// Canvas instance identifier.
    pub instance_id: String,
    /// Action name to invoke.
    pub action_name: String,
    /// Action input.
    pub input: Option<Value>,
    /// Host context supplied by the runtime.
    pub host: Option<CanvasHostContext>,
    /// Session working directory supplied by the runtime.
    pub working_directory: Option<String>,
    /// Guaranteed live session handle for this canvas callback.
    pub session: CanvasSession,
}

/// Provider-side canvas lifecycle handler.
///
/// <div class="warning">
///
/// **Experimental.** This type is part of an experimental wire-protocol surface
/// and may change or be removed in future SDK or CLI releases.
///
/// </div>
///
/// A session installs a single [`CanvasHandler`] (via
/// [`SessionCanvasOptions::with_handler`](crate::types::SessionCanvasOptions::with_handler)).
/// The handler receives every inbound `canvas.open` / `canvas.close` /
/// `canvas.action.invoke` JSON-RPC request the runtime issues for this
/// session and decides — typically by inspecting
/// [`CanvasOpenContext::canvas_id`] — which application-side canvas should
/// handle the call.
///
/// Prefer [`CanvasOpenContext::session`] over storing an owned `Session` in
/// external state filled after `resume_session` returns, because rehydration
/// can invoke `on_open` while `resume_session` is still in flight.
///
/// The SDK does not maintain a per-canvas registry; multiplexing across
/// declared canvases is the implementor's responsibility.
#[async_trait]
pub trait CanvasHandler: Send + Sync {
    /// Open a new canvas instance.
    async fn on_open(
        &self,
        ctx: CanvasOpenContext,
    ) -> CanvasResult<crate::generated::api_types::CanvasProviderOpenResult>;

    /// Handle a non-lifecycle action declared by the canvas.
    ///
    /// The returned value is sent to the model as the `invoke_canvas_action`
    /// tool result. To return text and images, as tool handlers do, serialize a
    /// [`ToolResultExpanded`](crate::types::ToolResultExpanded) (with
    /// `binary_results_for_llm`) into the returned value; any other value is
    /// rendered to the model as JSON text.
    async fn on_action(&self, _ctx: CanvasActionContext) -> CanvasResult<Value> {
        Err(CanvasError::no_handler())
    }

    /// Canvas was closed by the user or agent.
    async fn on_close(&self, _ctx: CanvasCloseContext) -> CanvasResult<()> {
        Ok(())
    }
}

#[cfg(test)]
mod tests;
