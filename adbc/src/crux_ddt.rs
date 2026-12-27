//! The prebuilt Crux ddt library (`native/README.md`): encodes one column the way Datagrok stores it. Loaded when it
//! is there; without it results go out as Arrow IPC.

use anyhow::{anyhow, bail, Context, Result};
use arrow::datatypes::ArrowNativeType;
use std::sync::OnceLock;

/// Names the library file; nothing is loaded without it.
pub const LIBRARY_VARIABLE: &str = "GROK_CRUX_DDT_LIB";
const ABI_VERSION: u32 = 1;

type EncodeFn = unsafe extern "C" fn(u32, *const u8, usize, *const u32, usize, *mut usize) -> *mut u8;
type FreeFn = unsafe extern "C" fn(*mut u8, usize);
type LastErrorFn = unsafe extern "C" fn(*mut usize) -> *const u8;

/// The columns of ddt.h's `ddt_d42_column`; missing values are Datagrok's sentinels (an empty string for text).
#[derive(Clone, Copy)]
pub enum Encoding {
    Int = 0,
    Double = 1,
    /// Microseconds since the epoch, UTC.
    DateTime = 2,
    /// A bit per row, in 32-bit words.
    Bool = 3,
    /// UTF-8 back to back.
    String = 4,
    /// Decimal strings, as `String`.
    BigInt = 5,
    /// `String` compressed however small, for a reader that merges it with other parts.
    StringPart = 6,
}

pub struct CruxDdt {
    encode: EncodeFn,
    free: FreeFn,
    last_error: LastErrorFn,
    _library: libloading::Library,
}

impl CruxDdt {
    /// The library, loaded once; `None` (and one warning) when it is not there or not usable.
    pub fn get() -> Option<&'static CruxDdt> {
        static LIBRARY: OnceLock<Option<CruxDdt>> = OnceLock::new();
        LIBRARY
            .get_or_init(|| {
                let path = std::env::var(LIBRARY_VARIABLE).ok()?;
                // the image names the file whether it was built with it or not
                if !std::path::Path::new(&path).is_file() {
                    tracing::info!(path, "No Crux ddt library, sending Arrow IPC");
                    return None;
                }
                match CruxDdt::load(&path) {
                    Ok(library) => Some(library),
                    Err(e) => {
                        tracing::warn!(path, error = %format!("{e:#}"), "Crux ddt library not loaded, sending Arrow IPC");
                        None
                    }
                }
            })
            .as_ref()
    }

    fn load(path: &str) -> Result<CruxDdt> {
        // SAFETY: the file is the operator's, and the signatures are those of its ddt.h for ABI_VERSION.
        unsafe {
            let library = libloading::Library::new(path)?;
            let abi = library.get::<unsafe extern "C" fn() -> u32>(b"ddt_abi_version")?();
            if abi != ABI_VERSION {
                bail!("API version {abi}, this binding speaks {ABI_VERSION}");
            }
            Ok(CruxDdt {
                encode: *library.get(b"ddt_d42_column").context("a library older than this binding")?,
                free: *library.get(b"ddt_free")?,
                last_error: *library.get(b"ddt_last_error")?,
                _library: library,
            })
        }
    }

    /// Appends the encoder id and data of a column of `rows` to `out`; `ends` is where each row's text ends, empty for
    /// others. Callable from any threads at once.
    pub fn encode<T: ArrowNativeType>(&self, encoding: Encoding, data: &[T], ends: &[u32], rows: usize, out: &mut Vec<u8>) -> Result<()> {
        let is_text = matches!(encoding, Encoding::String | Encoding::BigInt | Encoding::StringPart);
        assert_eq!(ends.len(), if is_text { rows } else { 0 });
        let mut len = 0;
        // SAFETY: `data` and `ends` are live slices of the lengths passed; the result is `len` bytes, ours to free.
        unsafe {
            let p = (self.encode)(encoding as u32, data.as_ptr().cast(), std::mem::size_of_val(data), ends.as_ptr(), rows, &mut len);
            if p.is_null() {
                let message = (self.last_error)(&mut len);
                let text = if message.is_null() { &[][..] } else { std::slice::from_raw_parts(message, len) };
                return Err(anyhow!("Crux ddt: {}", String::from_utf8_lossy(text)));
            }
            out.extend_from_slice(std::slice::from_raw_parts(p, len));
            (self.free)(p, len);
        }
        Ok(())
    }
}
