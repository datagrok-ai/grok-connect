//! The same batches as Arrow IPC and as d42. Core's `shared/ddt/test/serialization/adbc_d42_fixture_test.dart` reads
//! both and expects equal tables. To write its files (needs `GROK_CRUX_DDT_LIB`, native/README.md):
//! `D42_FIXTURES=<core>/shared/ddt/test/serialization/adbc cargo test --test d42_output`

use arrow::array::*;
use arrow::datatypes::*;
use grok_connect_adbc::crux_ddt::CruxDdt;
use grok_connect_adbc::{arrow_ipc, d42};
use std::sync::Arc;

const ROWS: usize = 3000;

/// `value` for each row, every seventh missing.
fn rows<T>(value: impl Fn(usize) -> T) -> Vec<Option<T>> {
    (0..ROWS).map(|i| (i % 7 != 3).then(|| value(i))).collect()
}

fn smiles(i: usize) -> String {
    format!("{}{}", "CC(=O)Nc1ccc(O)cc1".repeat(8), i * 7919 % 100_003)
}

fn columns() -> Vec<(&'static str, ArrayRef)> {
    let us = |i: usize| 1_700_000_000_000_000 + i as i64 * 61_000_000;
    let mut wide = rows(|i| i as i64);
    wide[1] = Some(i64::MIN);
    wide[2] = Some(9_007_199_254_740_993);
    let mut doubles = rows(|i| i as f64 / 8.0);
    doubles[1] = Some(f64::NAN);
    doubles[2] = Some(f64::NEG_INFINITY);
    vec![
        ("sequence", Arc::new(Int32Array::from_iter_values(0..ROWS as i32))),
        ("int8", Arc::new(Int8Array::from(rows(|i| i as i8)))),
        ("int32", Arc::new(Int32Array::from(rows(|i| (i as i32).wrapping_mul(1_000_003))))),
        ("uint16", Arc::new(UInt16Array::from(rows(|i| i as u16 * 20)))),
        ("fitting", Arc::new(Int64Array::from(rows(|i| i as i64 * 700 - 5000)))),
        ("wide", Arc::new(Int64Array::from(wide))),
        ("uint64", Arc::new(UInt64Array::from(rows(|i| u64::MAX - i as u64)))),
        ("float32", Arc::new(Float32Array::from(rows(|i| i as f32 / 3.0)))),
        ("float64", Arc::new(Float64Array::from(doubles))),
        ("decimal", Arc::new(Decimal128Array::from(rows(|i| i as i128 * 987_654_321_987_654_321)).with_precision_and_scale(38, 9).unwrap())),
        ("date", Arc::new(Date32Array::from(rows(|i| i as i32 * 11 - 9000)))),
        ("ts_s", Arc::new(TimestampSecondArray::from(rows(|i| us(i) / 1_000_000)))),
        ("ts_ms", Arc::new(TimestampMillisecondArray::from(rows(|i| us(i) / 1000 + i as i64)).with_timezone("UTC"))),
        ("ts_us", Arc::new(TimestampMicrosecondArray::from(rows(|i| us(i) + i as i64)))),
        ("ts_ns", Arc::new(TimestampNanosecondArray::from(rows(|i| us(i) * 1000)))),
        ("bool", Arc::new(BooleanArray::from(rows(|i| i % 3 == 0)))),
        ("text", Arc::new(StringArray::from(rows(|i| ["", "é", "\u{1f600}", "plain", "a\nb"][i % 5])))),
        ("smiles", Arc::new(StringArray::from(rows(smiles)))),
        ("dictionary", Arc::new(rows(|i| ["red", "green", "blue"][i % 3]).into_iter().collect::<DictionaryArray<Int32Type>>())),
        ("missing", Arc::new(StringArray::from(vec![None::<&str>; ROWS]))),
    ]
}

#[test]
fn batches_as_arrow_and_d42() {
    let Some(library) = CruxDdt::get() else {
        eprintln!("skipped: GROK_CRUX_DDT_LIB names no library");
        return;
    };
    let bigint = std::collections::HashMap::from([("datagrok.type".to_string(), "bigint".to_string())]);
    let mut fields: Vec<Field> = Vec::new();
    let mut arrays = Vec::new();
    for (name, array) in columns() {
        fields.push(Field::new(name, array.data_type().clone(), true));
        arrays.push(array);
    }
    fields.push(Field::new("tagged", DataType::Utf8, true).with_metadata(bigint));
    arrays.push(Arc::new(StringArray::from(rows(|i| format!("{}{i}", u64::MAX)))));
    let batch = RecordBatch::try_new(Arc::new(Schema::new(fields)), arrays).unwrap();

    for (name, batches) in [
        ("rows", vec![batch.slice(0, 100), batch.slice(100, 200)]),
        ("sliced", vec![batch.slice(1003, 37)]),
        ("empty", vec![batch.slice(0, 0)]),
        // enough distinct strings to be compressed
        ("compressed", vec![batch.project(&[batch.schema().index_of("smiles").unwrap()]).unwrap()]),
    ] {
        let mut plan = d42::Plan::new(&batches[0].schema(), false).unwrap();
        plan.see(&batches);
        let blob = d42::encode(library, &plan, &batches, 1).unwrap();
        let tail = i32::from_le_bytes(blob[blob.len() - 4..].try_into().unwrap()) as usize;
        assert!(tail + 4 < blob.len());
        if let Ok(dir) = std::env::var("D42_FIXTURES") {
            std::fs::create_dir_all(&dir).unwrap();
            // the test makes the strings of the compressed column (400 KB) itself
            if name != "compressed" {
                std::fs::write(format!("{dir}/{name}.arrow"), arrow_ipc::record_batches_to_ipc(&batches).unwrap()).unwrap();
            }
            std::fs::write(format!("{dir}/{name}.d42"), blob).unwrap();
        }
    }
}
