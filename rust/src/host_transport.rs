use tokio::task::JoinHandle;
use tokio_util::sync::CancellationToken;

use crate::generated::api_types::{
    HostEmptyResult, HostTransportRequest, HostTransportStartResult,
};
use crate::jsonrpc::error_codes;
use crate::{Client, Error, ErrorKind, WeakClientInner};

struct PendingTransportStart {
    start: Option<JoinHandle<Result<HostTransportStartResult, Error>>>,
    cleanup: Option<JoinHandle<Result<HostEmptyResult, Error>>>,
    cancellation: CancellationToken,
    client: WeakClientInner,
    runtime: tokio::runtime::Handle,
}

impl Drop for PendingTransportStart {
    fn drop(&mut self) {
        if let Some(cleanup) = self.cleanup.take() {
            self.runtime.spawn(async move {
                match cleanup.await {
                    Ok(Ok(_)) => {}
                    Ok(Err(error)) => {
                        tracing::warn!(%error, "Canceled listener cleanup failed");
                    }
                    Err(error) => {
                        tracing::warn!(%error, "Canceled listener cleanup task failed");
                    }
                }
            });
        }
        let Some(start) = self.start.take() else {
            return;
        };
        self.cancellation.cancel();
        let client = self.client.clone();
        self.runtime.spawn(async move {
            match start.await {
                Ok(Ok(result)) => {
                    if let Some(inner) = client.upgrade()
                        && let Err(error) = Client::from_inner(inner)
                            .rpc()
                            .host()
                            .transports()
                            .stop(HostTransportRequest {
                                transport_id: result.transport_id,
                            })
                            .await
                    {
                        tracing::warn!(%error, "Canceled listener cleanup failed");
                    }
                }
                Ok(Err(error))
                    if error.rpc_code() == Some(error_codes::REQUEST_CANCELLED)
                        && error.message() == Some("Request cancelled") => {}
                Ok(Err(error)) => {
                    tracing::warn!(%error, "Canceled listener startup failed");
                }
                Err(error) => {
                    tracing::warn!(%error, "Canceled listener startup task failed");
                }
            }
        });
    }
}

impl Client {
    pub(crate) async fn start_host_transport(
        &self,
        params: impl serde::Serialize,
        cancellation: CancellationToken,
    ) -> Result<HostTransportStartResult, Error> {
        if cancellation.is_cancelled() {
            return Err(Error::from_rpc(
                error_codes::REQUEST_CANCELLED.into(),
                "Request cancelled",
                None,
            ));
        }
        let cancellation = cancellation.child_token();
        let response = self.inner.rpc.send_request_with_cancellation(
            "host.transports.start",
            serde_json::to_value(params)?,
            cancellation.clone().cancelled_owned(),
        );
        // The task owns only the pending response, not the SDK connection.
        let start = tokio::spawn(async move {
            let result = Self::call_result(response.await?, None, false)?;
            Ok(serde_json::from_value(result)?)
        });
        let mut pending = PendingTransportStart {
            start: Some(start),
            cleanup: None,
            cancellation: cancellation.clone(),
            client: WeakClientInner::downgrade(&self.inner),
            runtime: tokio::runtime::Handle::current(),
        };
        let result = pending.start.as_mut().expect("start task").await;
        pending.start.take();
        let result = result.map_err(|error| Error::new(ErrorKind::Io, error))??;
        if cancellation.is_cancelled() {
            let client = self.clone();
            // Retain the stop response even if the caller drops during cleanup.
            pending.cleanup = Some(tokio::spawn(async move {
                client
                    .rpc()
                    .host()
                    .transports()
                    .stop(HostTransportRequest {
                        transport_id: result.transport_id,
                    })
                    .await
            }));
            let cleanup = pending.cleanup.as_mut().expect("cleanup task").await;
            pending.cleanup.take();
            cleanup.map_err(|error| Error::new(ErrorKind::Io, error))??;
            return Err(Error::from_rpc(
                error_codes::REQUEST_CANCELLED.into(),
                "Request cancelled",
                None,
            ));
        }
        Ok(result)
    }

    pub(crate) async fn wait_host_transport(
        &self,
        params: HostTransportRequest,
        cancellation: CancellationToken,
    ) -> Result<HostEmptyResult, Error> {
        if cancellation.is_cancelled() {
            return Err(Error::from_rpc(
                error_codes::REQUEST_CANCELLED.into(),
                "Request cancelled",
                None,
            ));
        }
        let response = self.inner.rpc.send_request_with_cancellation(
            "host.transports.wait",
            serde_json::to_value(params)?,
            cancellation.clone().cancelled_owned(),
        );
        let result = Self::call_result(response.await?, None, false)?;
        if cancellation.is_cancelled() {
            return Err(Error::from_rpc(
                error_codes::REQUEST_CANCELLED.into(),
                "Request cancelled",
                None,
            ));
        }
        Ok(serde_json::from_value(result)?)
    }
}

#[cfg(test)]
mod tests;
