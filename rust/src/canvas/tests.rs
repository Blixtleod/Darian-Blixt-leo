/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

#![cfg(test)]

use super::*;
use crate::generated::api_types::CanvasProviderOpenResult;
use crate::types::SessionId;

fn test_canvas_session() -> CanvasSession {
    let (client_stream, _server_stream) = tokio::io::duplex(1024);
    let (reader, writer) = tokio::io::split(client_stream);
    let client = Client::from_streams(
        crate::ClientMode::CodingAgent,
        reader,
        writer,
        std::path::PathBuf::from("."),
    )
    .expect("client");
    let (event_tx, _rx) = tokio::sync::broadcast::channel(1);
    CanvasSession::new(
        SessionId::from("s1"),
        client,
        CancellationToken::new(),
        event_tx.downgrade(),
    )
}

#[tokio::test]
async fn default_on_action_returns_no_handler_error() {
    struct OpenOnly;
    #[async_trait]
    impl CanvasHandler for OpenOnly {
        async fn on_open(&self, _ctx: CanvasOpenContext) -> CanvasResult<CanvasProviderOpenResult> {
            Ok(CanvasProviderOpenResult {
                url: None,
                title: None,
                status: None,
            })
        }
    }

    let err = OpenOnly
        .on_action(CanvasActionContext {
            session_id: SessionId::from("s1"),
            extension_id: "project:open-only".to_string(),
            canvas_id: "x".to_string(),
            instance_id: "x-1".to_string(),
            action_name: "anything".to_string(),
            input: Some(Value::Null),
            host: None,
            working_directory: None,
            session: test_canvas_session(),
        })
        .await
        .unwrap_err();

    assert_eq!(err.code, "canvas_action_no_handler");
}
