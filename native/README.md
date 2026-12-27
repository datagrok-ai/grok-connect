# The Crux ddt library

`libcrux_ddt.so` sorts, compresses and writes columns as Datagrok stores them (d42). Both connectors load it when
`GROK_CRUX_DDT_LIB` names it, and use it for a query when Datlas says the browser reads the result (`d42Level: 3` in the
QUERY options). It is a prebuilt binary of a private repository, called through its C API (`ddt_d42_column`,
`ddt_free`, `ddt_last_error`, `ddt_abi_version`), and it is optional:

| | With it | Without it |
|---|---|---|
| JDBC (`serialization/CruxDdt.java`) | string and bigint columns are written by the library | the Java encoders |
| ADBC (`src/crux_ddt.rs`, `src/d42.rs`) | results go out as d42, which Datlas relays | Arrow IPC, which Datlas re-encodes |

- `crux_ddt.json` pins a crux-core release (`ddt-ffi-v<n>`) and the sha256 of each file: `x64` (glibc, the ADBC image)
  and `x64-musl` (Alpine, the JDBC image). A change here rebuilds both images. The first release with
  `ddt_d42_column` and a musl build is `ddt-ffi-v5`.
- `fetch.sh <x64|x64-musl> <file>` downloads it with `GH_TOKEN`; without a token or a pin it does nothing and succeeds.
- The images copy `jdbc/native/` and `adbc/native/` (ignored by git but for `.gitkeep`). CI runs `fetch.sh` before
  building, with a token of the DatagrokCI GitHub App (the organization secret `DATAGROKCI_APP_KEY`) that only reads
  crux-core.
- Tests that need the library are skipped without `GROK_CRUX_DDT_LIB`: `CruxDdtTest` (JDBC), `tests/d42_output.rs` (ADBC).
