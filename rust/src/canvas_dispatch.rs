//! Inbound `canvas.*` JSON-RPC request dispatch helpers.
//!
//! Internal — public-facing trait lives in `crate::canvas`. Each helper
//! deserializes the generated wire request, calls the user-facing
//! [`CanvasHandler`] method, and serializes the result back onto JSON-RPC.

use std::sync::Arc;

use serde::Serialize;
use serde_json::Value;
use tracing::warn;

use crate::canvas::{
    CanvasActionContext, CanvasCloseContext, CanvasError, CanvasHandler, CanvasOpenContext,
    CanvasSession,
};
use crate::generated::api_types::{
    CanvasProviderCloseRequest, CanvasProviderInvokeActionRequest, CanvasProviderOpenRequest,
    rpc_methods,
};
use crate::{Client, JsonRpcRequest, JsonRpcResponse, error_codes};

async fn respond<T: Serialize>(client: &Client, request_id: u64, result: T) {
    let value = match serde_json::to_value(&result) {
        Ok(value) => value,
        Err(error) => {
            warn!(error = %error, "failed to serialize canvas response");
            send_error(
                client,
                request_id,
                error_codes::INTERNAL_ERROR,
                "serialization failure".to_owned(),
                None,
            )
            .await;
            return;
        }
    };

    let _ = client
        .send_response(&JsonRpcResponse {
            jsonrpc: "2.0".to_string(),
            id: request_id,
            result: Some(value),
            error: None,
        })
        .await;
}

async fn send_error(
    client: &Client,
    request_id: u64,
    code: i32,
    message: String,
    data: Option<Value>,
) {
    let _ = client
        .send_response(&JsonRpcResponse {
            jsonrpc: "2.0".to_string(),
            id: request_id,
            result: None,
            error: Some(crate::JsonRpcError {
                code: code.into(),
                message,
                data,
            }),
        })
        .await;
}

async fn send_canvas_error(client: &Client, request_id: u64, error: CanvasError) {
    let data = Some(serde_json::json!({
        "code": error.code,
        "message": error.message,
    }));
    send_error(
        client,
        request_id,
        error_codes::INTERNAL_ERROR,
        error.message,
        data,
    )
    .await;
}

async fn parse_params<T: serde::de::DeserializeOwned>(
    client: &Client,
    request: &JsonRpcRequest,
) -> Option<T> {
    let parsed = match request.params.as_ref() {
        Some(params) => T::deserialize(params),
        None => T::deserialize(&Value::Object(serde_json::Map::new())),
    };
    match parsed {
        Ok(params) => Some(params),
        Err(error) => {
            send_error(
                client,
                request.id,
                error_codes::INVALID_PARAMS,
                format!("invalid params: {error}"),
                None,
            )
            .await;
            None
        }
    }
}

fn canvas_handler_or_err(
    handler: Option<&Arc<dyn CanvasHandler>>,
) -> Result<Arc<dyn CanvasHandler>, CanvasError> {
    handler.cloned().ok_or_else(|| {
        CanvasError::new(
            "canvas_handler_unset",
            "No CanvasHandler installed on this session; call SessionCanvasOptions::with_handler before creating the session.",
        )
    })
}

async fn open(
    client: &Client,
    handler: &Arc<dyn CanvasHandler>,
    session: CanvasSession,
    request: JsonRpcRequest,
) {
    let Some(CanvasProviderOpenRequest {
        session_id,
        extension_id,
        canvas_id,
        instance_id,
        input,
        host,
        session: wire_session,
    }) = parse_params::<CanvasProviderOpenRequest>(client, &request).await
    else {
        return;
    };

    match handler
        .on_open(CanvasOpenContext {
            session_id,
            extension_id,
            canvas_id,
            instance_id,
            input,
            host,
            working_directory: wire_session.and_then(|s| s.working_directory),
            session,
        })
        .await
    {
        Ok(result) => respond(client, request.id, result).await,
        Err(error) => send_canvas_error(client, request.id, error).await,
    }
}

async fn close(
    client: &Client,
    handler: &Arc<dyn CanvasHandler>,
    session: CanvasSession,
    request: JsonRpcRequest,
) {
    let Some(CanvasProviderCloseRequest {
        session_id,
        extension_id,
        canvas_id,
        instance_id,
        host,
        session: wire_session,
    }) = parse_params::<CanvasProviderCloseRequest>(client, &request).await
    else {
        return;
    };

    match handler
        .on_close(CanvasCloseContext {
            session_id,
            extension_id,
            canvas_id,
            instance_id,
            host,
            working_directory: wire_session.and_then(|s| s.working_directory),
            session,
        })
        .await
    {
        Ok(()) => respond(client, request.id, Value::Null).await,
        Err(error) => send_canvas_error(client, request.id, error).await,
    }
}

async fn invoke_action(
    client: &Client,
    handler: &Arc<dyn CanvasHandler>,
    session: CanvasSession,
    request: JsonRpcRequest,
) {
    let Some(CanvasProviderInvokeActionRequest {
        session_id,
        extension_id,
        canvas_id,
        instance_id,
        action_name,
        input,
        host,
        session: wire_session,
    }) = parse_params::<CanvasProviderInvokeActionRequest>(client, &request).await
    else {
        return;
    };

    match handler
        .on_action(CanvasActionContext {
            session_id,
            extension_id,
            canvas_id,
            instance_id,
            action_name,
            input,
            host,
            working_directory: wire_session.and_then(|s| s.working_directory),
            session,
        })
        .await
    {
        Ok(result) => respond(client, request.id, result).await,
        Err(error) => send_canvas_error(client, request.id, error).await,
    }
}

/// Dispatch a `canvas.*` request to the appropriate handler. Returns `true`
/// if the request was a canvas method, `false` otherwise.
pub(crate) async fn dispatch(
    client: &Client,
    handler: Option<&Arc<dyn CanvasHandler>>,
    session: CanvasSession,
    request: JsonRpcRequest,
) -> bool {
    let method = request.method.as_str();
    if !method.starts_with("canvas.") {
        return false;
    }

    let handler = match canvas_handler_or_err(handler) {
        Ok(handler) => handler,
        Err(error) => {
            send_canvas_error(client, request.id, error).await;
            return true;
        }
    };

    match method {
        rpc_methods::CANVAS_OPEN => open(client, &handler, session, request).await,
        rpc_methods::CANVAS_CLOSE => close(client, &handler, session, request).await,
        rpc_methods::CANVAS_ACTION_INVOKE => {
            invoke_action(client, &handler, session, request).await
        }
        _ => {
            warn!(method = %method, "unknown canvas.* method");
            send_error(
                client,
                request.id,
                error_codes::METHOD_NOT_FOUND,
                format!("unknown method: {method}"),
                None,
            )
            .await;
        }
    }

    true
}
