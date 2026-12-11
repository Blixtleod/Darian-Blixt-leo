// Copyright (c) Microsoft Corporation. All rights reserved.

#![allow(clippy::unwrap_used)]

//! An embedder learns that the connection to the CLI is gone from the client:
//! `connection_closed` fires whenever the reader ends.

use std::time::Duration;

use copilot_sdk::Client;
use tokio::io::{AsyncWriteExt, duplex};
use tokio::time::timeout;

const TIMEOUT: Duration = Duration::from_secs(5);

fn client_over(cli_stdout: tokio::io::DuplexStream, cli_stdin: tokio::io::DuplexStream) -> Client {
    Client::from_streams(
        copilot_sdk::ClientMode::CodingAgent,
        cli_stdout,
        cli_stdin,
        std::env::temp_dir(),
    )
    .unwrap()
}

#[tokio::test]
async fn the_connection_closes_on_any_end_of_the_reader() {
    let cases: [(&str, &[u8]); 3] = [
        ("end of stream between frames", b""),
        (
            "end of stream inside a frame header",
            b"Content-Length: 100\r\n",
        ),
        (
            "end of stream inside a frame body",
            b"Content-Length: 100\r\n\r\n{\"jsonrpc\"",
        ),
    ];

    for (name, bytes) in cases {
        let (client_write, _cli_stdin) = duplex(64 * 1024);
        let (mut writer, client_read) = duplex(64 * 1024);
        let client = client_over(client_read, client_write);
        let closed = client.connection_closed();
        assert!(
            !closed.is_cancelled(),
            "{name}: closed before the reader ended"
        );

        writer.write_all(bytes).await.unwrap();
        drop(writer);

        timeout(TIMEOUT, closed.cancelled())
            .await
            .unwrap_or_else(|_| panic!("{name}: the connection must report that it closed"));
    }
}

#[tokio::test]
async fn cancelling_a_handed_out_token_closes_nothing() {
    let (client_write, _cli_stdin) = duplex(64 * 1024);
    let (_writer, client_read) = duplex(64 * 1024);
    let client = client_over(client_read, client_write);

    client.connection_closed().cancel();

    assert!(
        !client.connection_closed().is_cancelled(),
        "cancelling a handed-out token must not close the connection"
    );
}
