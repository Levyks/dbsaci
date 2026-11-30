# Changelog

## 0.3.5

- Reassemble ojdbc Execute messages fragmented at the driver's 8181-byte DATA payload limit, fixing `execute SQL length does not match header` for long SQL and hundreds of bind markers.
- Return the server cursor id in JDBC end-of-call frames and resolve thin-client `REEXECUTE` / `REEXECUTE_AND_FETCH` by that cursor, preventing cached-statement mix-ups; decode re-executed temporal bind rows unambiguously.
- Fix `Connection.isValid()` (HikariCP / health checks) returning false after a statement: a deferred cursor close piggybacked on ojdbc's PING was not stripped, so the ping went unanswered. Housekeeping calls (PING, SET_END_TO_END, SET_SCHEMA) are now recognised behind a piggyback; `clients/java` probes `isValid` after queries, large Executes and big fetches.
- Honour ojdbc's deferred `CLOSE_CURSORS`: a JDBC statement closed before its rows were all fetched now releases its backend stream. On PostgreSQL the next query used to wait on it forever.
- Log backend query failures with the real backend name, session id, operation, and truncated translated SQL.
- MariaDB startup installs or upgrades a missing or stale `dbsaci_sys` dictionary when a configured login is allowed to, and otherwise refuses the server unless `--allow-stale-dictionary` / `DBSACI_ALLOW_STALE_DICTIONARY` is explicitly set (it used to start and fail later at the first dictionary query).
- Extend the real-ojdbc regression probe for outer-join and computed NULLs across NUMBER/DATE/TIMESTAMP/VARCHAR2, 300/500-bind IN lists, 4 KiB/32 KiB SQL text, and alternating cached `LAST_BILLING`/`DAY_BILLING` statements.
