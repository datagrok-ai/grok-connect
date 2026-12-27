//! Arrow batches as d42, Datagrok's table format (core `docs/D42_BINARY_FORMAT.md`), ready for the browser: Datlas
//! relays them untouched. The container is written here as the Java connector writes it (`TablesBlob.java`,
//! `BufferAccessor.java`), the columns by [`CruxDdt`]. Values are those of Datlas's `ArrowReader`.

use crate::crux_ddt::{CruxDdt, Encoding};
use anyhow::{Context, Result};
use arrow::array::*;
use arrow::compute::cast;
use arrow::datatypes::*;
use arrow::record_batch::RecordBatch;
use rayon::prelude::*;
use std::io::Write;

/// The writer level these columns need of their reader (core `ColumnTypeMeta.writerLevel`).
pub const LEVEL: u64 = 3;

const VERSION: &str = "0.1.0-21a23d8e";
const UINT8_LIST: u16 = 0xA103;
const INT32_LIST: u16 = 0xA108;
const COLUMN: u16 = 0xA000 + 40;
const DATA_FRAME: u16 = 0xA000 + 41;
const STRING_MAP: u16 = 0xA000 + 42;

const INT_NULL: i32 = i32::MIN;
const FLOAT_NULL: f64 = 2.6789344063684636e-34;

/// Below this many values a chunk's columns are encoded on one thread.
const PARALLEL_VALUES: usize = 20_000;

/// Datagrok's type of a column.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Kind {
    Int,
    Double,
    DateTime,
    Bool,
    String,
    BigInt,
    /// 64-bit integers sent as `int` until a value does not fit one, `bigint` from then on (Java `BigIntColumn`).
    FittingInt,
}

impl Kind {
    fn name(self) -> &'static str {
        match self {
            Kind::Int | Kind::FittingInt => "int",
            Kind::Double => "double",
            Kind::DateTime => "datetime",
            Kind::Bool => "bool",
            Kind::String => "string",
            Kind::BigInt => "bigint",
        }
    }
}

/// How a query's columns are written.
#[derive(Clone, Debug)]
pub struct Plan {
    kinds: Vec<Kind>,
    names: Vec<String>,
}

impl Plan {
    /// `None` when a column has a type Datlas has to read from Arrow itself (nested, binary, times).
    pub fn new(schema: &Schema, int8_as_int32: bool) -> Option<Plan> {
        let mut names: Vec<String> = Vec::new();
        let mut kinds = Vec::new();
        for field in schema.fields() {
            names.push(unique_name(field.name(), &names));
            kinds.push(kind(field, int8_as_int32)?);
        }
        Some(Plan { kinds, names })
    }

    /// Takes the values of the next chunk into account. Chunks must come in order, before they are encoded.
    pub fn see(&mut self, batches: &[RecordBatch]) {
        for (i, kind) in self.kinds.iter_mut().enumerate() {
            if *kind == Kind::FittingInt && !batches.iter().all(|b| fits_int32(b.column(i))) {
                *kind = Kind::BigInt;
            }
        }
    }
}

fn kind(field: &Field, int8_as_int32: bool) -> Option<Kind> {
    let is_string = |t: &DataType| matches!(t, DataType::Utf8 | DataType::LargeUtf8 | DataType::Utf8View);
    Some(match field.data_type() {
        DataType::Boolean => Kind::Bool,
        DataType::Int8 | DataType::Int16 | DataType::Int32 | DataType::UInt8 | DataType::UInt16 => Kind::Int,
        DataType::Int64 | DataType::UInt64 | DataType::UInt32 if int8_as_int32 => Kind::FittingInt,
        DataType::Int64 | DataType::UInt64 | DataType::UInt32 => Kind::BigInt,
        DataType::Float32 | DataType::Float64 => Kind::Double,
        DataType::Decimal32(..) | DataType::Decimal64(..) | DataType::Decimal128(..) | DataType::Decimal256(..) => Kind::Double,
        DataType::Date32 | DataType::Date64 | DataType::Timestamp(..) => Kind::DateTime,
        t if is_string(t) && field.metadata().get("datagrok.type").is_some_and(|t| t == "bigint") => Kind::BigInt,
        t if is_string(t) => Kind::String,
        DataType::Dictionary(_, t) if is_string(t) => Kind::String,
        _ => return None,
    })
}

/// `name`, numbered when a column before it has it (Java `DataFrame.getUniqueName`).
fn unique_name(name: &str, taken: &[String]) -> String {
    let free = |candidate: &str| !taken.iter().any(|t| t.to_lowercase() == candidate.to_lowercase());
    if free(name) {
        return name.to_string();
    }
    let numbered = name.strip_suffix(')').and_then(|s| s.rsplit_once(" (")).and_then(|(core, n)| Some((core, n.parse::<u32>().ok()?)));
    let (core, from) = numbered.unwrap_or((name, 1));
    (from..).map(|i| format!("{core} ({i})")).find(|n| free(n)).expect("some number is free")
}

fn fits_int32(array: &ArrayRef) -> bool {
    fn within<T: ArrowPrimitiveType>(array: &ArrayRef, fits: impl Fn(T::Native) -> bool) -> bool {
        array.as_primitive::<T>().iter().flatten().all(fits)
    }
    match array.data_type() {
        DataType::Int64 => within::<Int64Type>(array, |v| v > i32::MIN as i64 && v <= i32::MAX as i64),
        DataType::UInt64 => within::<UInt64Type>(array, |v| v <= i32::MAX as u64),
        _ => within::<UInt32Type>(array, |v| v <= i32::MAX as u32),
    }
}

/// `batches` (of one schema) as one d42 table, `chunk` its number in the result from 1.
pub fn encode(library: &CruxDdt, plan: &Plan, batches: &[RecordBatch], chunk: usize) -> Result<Vec<u8>> {
    let schema = batches.first().context("no batches")?.schema();
    let batch = arrow::compute::concat_batches(&schema, batches)?;
    let columns = encode_columns(library, plan, &batch, chunk > 1)?;

    let tags = [("chunkNumber", chunk.to_string())];
    let mut w = Writer(Vec::with_capacity(columns.iter().map(Vec::len).sum::<usize>() + 4096));
    w.code(DATA_FRAME);
    w.int64(batch.num_rows());
    w.int64(columns.len());
    w.null_string();
    w.string_map(&tags);
    let mut offsets = Vec::with_capacity(columns.len());
    for column in &columns {
        offsets.push(w.0.len() as i32);
        w.0.extend_from_slice(column);
    }

    let info = w.0.len();
    let columns_info: Vec<_> = plan.names.iter().zip(&plan.kinds)
        .map(|(name, kind)| serde_json::json!({"#type": "ColumnInfo", "name": name, "type": kind.name()}))
        .collect();
    w.string(&serde_json::json!({
        "#type": "TablesBlob", "version": VERSION,
        "tables": [{
            "#type": "TableInfo", "columns": columns_info, "rowCount": batch.num_rows(), "colCount": columns.len(),
            "tags": tags.iter().cloned().collect::<std::collections::BTreeMap<_, _>>(),
        }],
    }).to_string());
    w.int32_list(&[0]);
    w.int32_list(&offsets);
    w.string(VERSION);
    let tail = w.0.len() - info;
    w.int32(tail as i32);
    Ok(w.0)
}

/// `later`: a chunk after the first, which the client merges into it.
fn encode_columns(library: &CruxDdt, plan: &Plan, batch: &RecordBatch, later: bool) -> Result<Vec<Vec<u8>>> {
    let count = batch.num_columns();
    let one = |i: usize| {
        encode_column(library, &plan.names[i], plan.kinds[i], batch.column(i), later)
            .with_context(|| format!("Column '{}'", plan.names[i]))
    };
    if batch.num_rows() * count < PARALLEL_VALUES {
        (0..count).map(one).collect()
    }
    else {
        (0..count).into_par_iter().map(one).collect()
    }
}

fn encode_column(library: &CruxDdt, name: &str, kind: Kind, array: &ArrayRef, later: bool) -> Result<Vec<u8>> {
    let mut w = Writer(Vec::new());
    w.code(COLUMN);
    w.string(name);
    w.string(kind.name());
    w.string_map(&[]);
    let (rows, out) = (array.len(), &mut w.0);
    match kind {
        Kind::Int | Kind::FittingInt => {
            let ints = cast(array, &DataType::Int32)?;
            library.encode(Encoding::Int, &filled::<Int32Type, _>(&ints, INT_NULL, |v| v), &[], rows, out)
        }
        Kind::Double => library.encode(Encoding::Double, &doubles(array)?, &[], rows, out),
        Kind::DateTime => library.encode(Encoding::DateTime, &microseconds(array)?, &[], rows, out),
        Kind::Bool => {
            let array = array.as_boolean();
            // a missing value is false, as Datagrok's bool columns have none
            let bits = array.nulls().map_or_else(|| array.values().clone(), |n| array.values() & n.inner());
            let mut words = vec![0u32; bits.len().div_ceil(32)];
            bits.set_indices().for_each(|i| words[i / 32] |= 1 << (i % 32));
            library.encode(Encoding::Bool, &words, &[], rows, out)
        }
        Kind::String => with_text(array, |text, ends| {
            library.encode(if later { Encoding::StringPart } else { Encoding::String }, text, ends, rows, out)
        }),
        Kind::BigInt if array.data_type().is_integer() => {
            let (text, ends) = digits(array);
            library.encode(Encoding::BigInt, &text, &ends, rows, out)
        }
        Kind::BigInt => with_text(array, |text, ends| library.encode(Encoding::BigInt, text, ends, rows, out)),
    }?;
    Ok(w.0)
}

fn filled<T: ArrowPrimitiveType, V: Copy>(array: &dyn Array, none: V, value: impl Fn(T::Native) -> V) -> Vec<V> {
    let array = array.as_primitive::<T>();
    let mut values: Vec<V> = array.values().iter().map(|&v| value(v)).collect();
    if let Some(nulls) = array.nulls() {
        (0..values.len()).filter(|&i| nulls.is_null(i)).for_each(|i| values[i] = none);
    }
    values
}

fn doubles(array: &ArrayRef) -> Result<Vec<f64>> {
    Ok(match array.data_type() {
        DataType::Float32 => filled::<Float32Type, _>(array, FLOAT_NULL, |v| v as f64),
        DataType::Float64 => filled::<Float64Type, _>(array, FLOAT_NULL, |v| v),
        DataType::Decimal128(_, scale @ 0..=22) => {
            // both exact, so the quotient is the double nearest to the decimal
            let (exact, power) = (1i128 << 53, 10f64.powi(*scale as i32));
            let decimals = array.as_primitive::<Decimal128Type>();
            let mut values = filled::<Decimal128Type, _>(array, FLOAT_NULL, |v| v as f64 / power);
            for i in (0..values.len()).filter(|&i| decimals.is_valid(i) && decimals.value(i).abs() > exact) {
                values[i] = decimals.value_as_string(i).parse()?;
            }
            values
        }
        _ => {
            let text = cast(array, &DataType::Utf8)?;
            text.as_string::<i32>().iter().map(|v| v.map_or(Ok(FLOAT_NULL), str::parse)).collect::<Result<_, _>>()?
        }
    })
}

fn microseconds(array: &ArrayRef) -> Result<Vec<f64>> {
    Ok(match array.data_type() {
        DataType::Date32 => filled::<Date32Type, _>(array, FLOAT_NULL, |v| v as f64 * 86_400_000_000.0),
        DataType::Date64 => filled::<Date64Type, _>(array, FLOAT_NULL, |v| v as f64 * 1000.0),
        DataType::Timestamp(TimeUnit::Second, _) => filled::<TimestampSecondType, _>(array, FLOAT_NULL, |v| v as f64 * 1e6),
        DataType::Timestamp(TimeUnit::Millisecond, _) => filled::<TimestampMillisecondType, _>(array, FLOAT_NULL, |v| v as f64 * 1000.0),
        DataType::Timestamp(TimeUnit::Microsecond, _) => filled::<TimestampMicrosecondType, _>(array, FLOAT_NULL, |v| v as f64),
        // whole microseconds, a part of one dropped, as Datlas does with Arrow
        _ => filled::<TimestampNanosecondType, _>(array, FLOAT_NULL, |v| (v / 1000) as f64),
    })
}

fn digits(array: &ArrayRef) -> (Vec<u8>, Vec<u32>) {
    fn write<T: ArrowPrimitiveType>(array: &ArrayRef) -> (Vec<u8>, Vec<u32>)
    where
        T::Native: itoa::Integer,
    {
        let (mut text, mut ends, mut buffer) = (Vec::with_capacity(array.len() * 12), Vec::with_capacity(array.len()), itoa::Buffer::new());
        for v in array.as_primitive::<T>() {
            if let Some(v) = v {
                text.extend_from_slice(buffer.format(v).as_bytes());
            }
            ends.push(text.len() as u32);
        }
        (text, ends)
    }
    match array.data_type() {
        DataType::Int64 => write::<Int64Type>(array),
        DataType::UInt64 => write::<UInt64Type>(array),
        _ => write::<UInt32Type>(array),
    }
}

/// Calls `f` with the strings of `array` back to back and their ends, in place when nothing has to be dropped.
fn with_text<R>(array: &ArrayRef, f: impl FnOnce(&[u8], &[u32]) -> Result<R>) -> Result<R> {
    let strings = cast(array, &DataType::Utf8)?;
    let strings = strings.as_string::<i32>();
    let offsets = strings.value_offsets();
    let (from, to) = (offsets[0] as usize, offsets[strings.len()] as usize);
    // a missing value may still have bytes under it
    let hidden = strings.nulls().is_some_and(|n| (0..strings.len()).any(|i| n.is_null(i) && offsets[i] != offsets[i + 1]));
    if !hidden {
        let ends: Vec<u32> = offsets[1..].iter().map(|&o| o as u32 - from as u32).collect();
        return f(&strings.value_data()[from..to], &ends);
    }
    let (mut text, mut ends) = (Vec::with_capacity(to - from), Vec::with_capacity(strings.len()));
    for s in strings {
        text.extend_from_slice(s.unwrap_or("").as_bytes());
        ends.push(text.len() as u32);
    }
    f(&text, &ends)
}

pub fn gzip(bytes: &[u8], level: u32) -> Result<Vec<u8>> {
    let mut encoder = flate2::write::GzEncoder::new(Vec::with_capacity(bytes.len() / 2), flate2::Compression::new(level));
    encoder.write_all(bytes)?;
    Ok(encoder.finish()?)
}

/// Java's `BufferAccessor`, the parts a container needs.
struct Writer(Vec<u8>);

impl Writer {
    fn code(&mut self, code: u16) {
        self.0.extend_from_slice(&code.to_le_bytes());
    }

    fn int32(&mut self, v: i32) {
        self.0.extend_from_slice(&v.to_le_bytes());
    }

    /// d42's Int64 is a float64: JavaScript has no int64.
    fn int64(&mut self, v: usize) {
        self.0.extend_from_slice(&(v as f64).to_le_bytes());
    }

    fn string(&mut self, s: &str) {
        self.code(UINT8_LIST);
        self.int64(s.len());
        self.0.extend_from_slice(s.as_bytes());
    }

    fn null_string(&mut self) {
        self.code(UINT8_LIST);
        self.0.extend_from_slice(&(-1f64).to_le_bytes());
    }

    fn string_map(&mut self, map: &[(&str, String)]) {
        self.code(STRING_MAP);
        self.int32(map.len() as i32);
        for (key, value) in map {
            self.string(key);
            self.string(value);
        }
    }

    fn int32_list(&mut self, values: &[i32]) {
        self.code(INT32_LIST);
        self.int64(values.len());
        values.iter().for_each(|&v| self.int32(v));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn names_are_numbered_as_in_java() {
        let mut names: Vec<String> = Vec::new();
        for n in ["a", "A", "a", "b (3)", "b (3)", "x (y)", "x (y)"] {
            names.push(unique_name(n, &names));
        }
        assert_eq!(names, ["a", "A (1)", "a (2)", "b (3)", "b (4)", "x (y)", "x (y) (1)"]);
    }

    #[test]
    fn a_wide_value_turns_the_column_into_bigint_for_good() {
        let schema = Arc::new(Schema::new(vec![Field::new("n", DataType::Int64, true)]));
        let batch = |v: Vec<Option<i64>>| RecordBatch::try_new(schema.clone(), vec![Arc::new(Int64Array::from(v))]).unwrap();
        let mut plan = Plan::new(&schema, true).unwrap();
        let mut seen = Vec::new();
        for v in [vec![Some(1), None], vec![Some(i32::MIN as i64)], vec![Some(2)]] {
            plan.see(&[batch(v)]);
            seen.push(plan.kinds[0].name());
        }
        assert_eq!(seen, ["int", "bigint", "bigint"]);
        assert_eq!(Plan::new(&schema, false).unwrap().kinds, [Kind::BigInt]);
    }

    #[test]
    fn nested_and_binary_columns_stay_arrow() {
        for t in [DataType::Binary, DataType::new_list(DataType::Int32, true), DataType::Time32(TimeUnit::Second)] {
            assert!(Plan::new(&Schema::new(vec![Field::new("c", t, true)]), true).is_none());
        }
    }

    #[test]
    fn decimals_are_the_nearest_doubles() {
        let values = vec![Some(123_456_789), None, Some(-1), Some(12_345_678_901_234_567_890_123)];
        let array: ArrayRef = Arc::new(Decimal128Array::from(values).with_precision_and_scale(38, 5).unwrap());
        assert_eq!(doubles(&array).unwrap(), [1234.56789, FLOAT_NULL, -0.00001, 123456789012345678.90123]);
    }

    #[test]
    fn bytes_under_a_missing_string_are_dropped() {
        let nulls = arrow::buffer::NullBuffer::from(vec![true, false, true]);
        let array = StringArray::new(arrow::buffer::OffsetBuffer::new(vec![0, 1, 3, 4].into()), arrow::buffer::Buffer::from("axxb".as_bytes()), Some(nulls));
        for (array, text, ends) in [(array.clone(), "ab", vec![1, 1, 2]), (array.slice(2, 1), "b", vec![1])] {
            with_text(&(Arc::new(array) as ArrayRef), |t, e| {
                assert_eq!((std::str::from_utf8(t).unwrap(), e), (text, &ends[..]));
                Ok(())
            }).unwrap();
        }
    }
}
