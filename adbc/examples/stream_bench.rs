//! How fast a result leaves the connector: a table made in memory, streamed over a real WebSocket to a client that
//! acknowledges at once. Prints rows, chunks, bytes and time for Arrow IPC, d42 and gzipped d42.
//! `cargo run --release --example stream_bench [rows] [file of SMILES, one a line] [directory for the d42 chunks]`

use anyhow::Result;
use arrow::array::*;
use arrow::record_batch::RecordBatch;
use futures_util::{SinkExt, StreamExt};
use grok_connect_adbc::config::Config;
use grok_connect_adbc::protocol::*;
use grok_connect_adbc::providers::{ConnectionParams, DbProvider, ProviderRegistry};
use grok_connect_adbc::query::params::SqlDialect;
use grok_connect_adbc::state::{AppState, ConnectionPoolManager, PoolDatabase};
use std::sync::Arc;
use std::time::Instant;
use tokio_tungstenite::tungstenite::Message;

const BATCH_ROWS: usize = 8192;

struct TableProvider(Vec<RecordBatch>);

impl SqlDialect for TableProvider {}

impl DbProvider for TableProvider {
    fn name(&self) -> &str {
        "Table"
    }
    fn descriptor(&self) -> DataSourceDescriptor {
        unimplemented!()
    }
    fn build_pool_database(&self, _: &ConnectionParams) -> Result<PoolDatabase> {
        unimplemented!()
    }
    fn probe(&self) -> Result<()> {
        Ok(())
    }
    fn connection_params(&self, _: &DataConnection) -> Result<ConnectionParams> {
        unimplemented!()
    }
    fn test_connection(&self, _: &DataConnection, _: &ConnectionPoolManager) -> Result<()> {
        Ok(())
    }
    fn execute_query_streaming(&self, _: &FuncCall, _: &ConnectionPoolManager, tx: tokio::sync::mpsc::Sender<RecordBatch>) -> Result<()> {
        for batch in &self.0 {
            tx.blocking_send(batch.clone())?;
        }
        Ok(())
    }
}

fn table(rows: usize, smiles: Option<Vec<String>>) -> Vec<RecordBatch> {
    let mut seed = 7u64;
    let mut random = move |n: u64| {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
        (seed >> 33) % n
    };
    const GROUPS: [&str; 12] = ["C(=O)N", "c1ccccc1", "CC", "OC", "N1CCNCC1", "S(=O)(=O)", "C#N", "F", "Cl", "c1ccncc1", "[C@@H]", "C1CCCC1"];
    let smiles = smiles.unwrap_or_else(|| (0..rows).map(|_| (0..random(6) + 4).map(|_| GROUPS[random(12) as usize]).collect()).collect());
    (0..rows).step_by(BATCH_ROWS).map(|from| {
        let range = from..(from + BATCH_ROWS).min(rows);
        RecordBatch::try_from_iter([
            ("id", Arc::new(Int64Array::from_iter_values(range.clone().map(|i| i as i64))) as ArrayRef),
            ("code", Arc::new(StringArray::from_iter_values(range.clone().map(|i| format!("CMP-{:09}", i * 7919 % 100_000_007))))),
            ("smiles", Arc::new(StringArray::from_iter_values(range.clone().map(|i| &smiles[i % smiles.len()])))),
            ("category", Arc::new(StringArray::from_iter_values(range.clone().map(|_| format!("category {}", random(50)))))),
            ("mw", Arc::new(Float64Array::from_iter_values(range.clone().map(|_| random(80_000) as f64 / 100.0)))),
            ("logp", Arc::new(Float64Array::from_iter_values(range.clone().map(|_| random(1000) as f64 / 100.0 - 3.0)))),
            ("created", Arc::new(TimestampMicrosecondArray::from_iter_values(range.clone().map(|_| 1_600_000_000_000_000 + random(100_000_000) as i64 * 1_000_000)))),
            ("active", Arc::new(BooleanArray::from_iter(range.map(|_| Some(random(2) == 0))))),
        ]).unwrap()
    }).collect()
}

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().collect();
    let rows = args.get(1).map_or(1_000_000, |a| a.parse().expect("rows"));
    let smiles = args.get(2).filter(|p| !p.is_empty()).map(|p| std::fs::read_to_string(p).unwrap().lines().map(String::from).collect());
    let mut registry = ProviderRegistry::new();
    registry.register(Arc::new(TableProvider(table(rows, smiles))));
    let state = AppState { registry: Arc::new(registry), pool_manager: Arc::new(ConnectionPoolManager::new(1, 1)), config: Arc::new(Config::from_env()) };
    let app = axum::Router::new()
        .route("/query_socket", axum::routing::get(grok_connect_adbc::routes::query_socket::query_socket_upgrade))
        .with_state(state);
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await?;
    let url = format!("ws://{}/query_socket", listener.local_addr()?);
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });

    for (name, options) in [
        ("Arrow IPC", serde_json::json!({})),
        ("d42", serde_json::json!({"d42Level": 3, "int8AsInt32": true})),
        ("d42, gzip 1", serde_json::json!({"d42Level": 3, "int8AsInt32": true, "compressChunks": true, "gzipLevel": 1})),
    ] {
        for pass in 0..3 {
            let (mut socket, _) = tokio_tungstenite::connect_async(&url).await?;
            let start = Instant::now();
            let (mut first, mut bytes, mut chunks, mut announced) = (None, 0, 0, String::new());
            while let Some(message) = socket.next().await {
                match message? {
                    Message::Text(t) if t.starts_with("CONNECTED") => {
                        let call = serde_json::json!({"id": "1", "func": {"query": "", "connection": {"dataSource": "Table"}}, "options": options});
                        socket.send(Message::Text(format!("QUERY {call}"))).await?;
                    }
                    Message::Text(t) if t.starts_with("DATAFRAME") => {
                        announced = t.splitn(5, ' ').nth(4).unwrap_or("").to_string();
                        socket.send(Message::Text("DATAFRAME PART SIZE RECEIVED".into())).await?;
                    }
                    Message::Text(t) if t.starts_with("COMPLETED") => socket.send(Message::Text("COMPLETED_OK".into())).await?,
                    Message::Text(t) if t.starts_with("EOF") => break,
                    Message::Text(t) => anyhow::bail!("{t}"),
                    Message::Binary(b) => {
                        first.get_or_insert(start.elapsed());
                        if let (Some(dir), "d42") = (args.get(3), name) {
                            std::fs::write(format!("{dir}/{chunks}.d42"), &b)?;
                        }
                        (bytes, chunks) = (bytes + b.len(), chunks + 1);
                        socket.send(Message::Text("PART OK".into())).await?;
                    }
                    _ => {}
                }
            }
            if pass > 0 {
                println!("{name} [{announced}]: {} ms, first chunk {} ms, {chunks} chunks, {:.1} MB",
                    start.elapsed().as_millis(), first.unwrap_or_default().as_millis(), bytes as f64 / 1e6);
            }
        }
    }
    Ok(())
}
