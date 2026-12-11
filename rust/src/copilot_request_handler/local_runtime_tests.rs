/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *--------------------------------------------------------------------------------------------*/

#![cfg(test)]

use super::*;

#[test]
fn wire_headers_preserve_utf8_and_repeated_values_but_drop_controls() {
    let wire = HashMap::from([(
        "x-display-name".to_owned(),
        vec![
            "Jos\u{e9}".to_owned(),
            "second".to_owned(),
            "bad\r\nvalue".to_owned(),
        ],
    )]);
    let headers = headers_from_wire(&wire);
    assert_eq!(
        headers
            .get_all("x-display-name")
            .iter()
            .map(HeaderValue::as_bytes)
            .collect::<Vec<_>>(),
        vec!["Jos\u{e9}".as_bytes(), b"second".as_slice()]
    );
}

struct LocalHandler;

#[async_trait]
impl CopilotRequestHandler for LocalHandler {
    async fn send_request(
        &self,
        _request: CopilotHttpRequest,
        _ctx: &CopilotRequestContext,
    ) -> Result<CopilotHttpResponse, CopilotRequestError> {
        Ok(CopilotHttpResponse::new(
            200,
            None,
            HeaderMap::new(),
            Box::pin(futures_util::stream::empty()),
        ))
    }

    async fn open_websocket(
        &self,
        _ctx: &CopilotRequestContext,
        _response: CopilotWebSocketResponse,
    ) -> Result<Box<dyn CopilotWebSocketHandler>, CopilotRequestError> {
        Ok(Box::new(LocalWebSocket))
    }
}

struct LocalWebSocket;

#[async_trait]
impl CopilotWebSocketHandler for LocalWebSocket {
    async fn send_request_message(
        &self,
        _message: CopilotWebSocketMessage,
    ) -> Result<(), CopilotRequestError> {
        Ok(())
    }

    async fn close(&self) -> Result<(), CopilotRequestError> {
        Ok(())
    }
}

#[test]
fn local_runtime_keeps_explicit_http_and_websocket_handlers() {
    let _handler: Arc<dyn CopilotRequestHandler> = Arc::new(LocalHandler);
}
