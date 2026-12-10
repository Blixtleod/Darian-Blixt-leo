// Copyright (c) Microsoft Corporation. All rights reserved.

//! Host diagnostics before authentication or session startup.

use std::path::Path;

pub use crate::rpc::DebugCollectLogsResult;
use crate::{
    AttachedInProcessRuntimeOptions, Client, ClientMode, ClientOptions, Error, RuntimeConnection,
    StopErrors,
};

/// A narrow SDK connection to the loaded process's diagnostic collector.
///
/// Unlike an owned runtime host, this connection starts no authentication owner,
/// environment registration, logging, or session. Existing hosts should use their
/// original client's `debug.collectLogsForHost` method instead.
pub struct ProcessDiagnostics {
    client: Client,
    _server: crate::ffi::ProcessDiagnosticsServer,
}

impl ProcessDiagnostics {
    /// Open the supplied runtime image without full host startup.
    ///
    /// The SDK owns the connection and its diagnostic server until this handle drops.
    pub async fn open(runtime_library_path: &Path) -> Result<Self, Error> {
        let image = runtime_library_path.to_path_buf();
        let server = tokio::task::spawn_blocking(move || {
            crate::ffi::ProcessDiagnosticsServer::create(&image)
        })
        .await
        .map_err(|error| crate::Error::with_message(crate::ErrorKind::Io, error.to_string()))??;
        let client = Client::start(ClientOptions::new(ClientMode::CodingAgent).with_runtime(
            RuntimeConnection::AttachedInProcess(AttachedInProcessRuntimeOptions {
                server_id: server.id(),
                runtime_library_path: runtime_library_path.to_path_buf(),
                session_binding: None,
                run_on_ui_thread: None,
                file_logging_path: None,
            }),
        ))
        .await?;
        Ok(Self {
            client,
            _server: server,
        })
    }

    /// Collect explicit diagnostic paths with request-local environment redaction.
    ///
    /// `request` is an internal `debug.collectLogsForHost` request.
    pub async fn collect_logs(
        &self,
        request: serde_json::Value,
    ) -> Result<DebugCollectLogsResult, Error> {
        let request: crate::rpc::DebugCollectLogsForHostRequest = serde_json::from_value(request)?;
        self.client
            .rpc()
            .debug()
            .collect_logs_for_host(request)
            .await
    }

    /// Close this connection. Later collection requests fail.
    pub async fn close(&self) -> Result<(), StopErrors> {
        self.client.stop().await
    }
}
