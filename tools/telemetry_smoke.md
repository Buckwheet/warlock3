# Telemetry smoke test: manual two-tab acceptance steps

Manual steps for a live two-tab session. Requires a working Warlock install with
two characters connected in two tabs.

## Steps

1. Launch with `--profile` (or Help -> Performance -> Start profiling). This starts live telemetry.
2. Connect two characters in two tabs and keep the session running for a bit.
3. List the `telemetry-<pid>/` directory under the user data dir (`telemetry-<pid>`, where `<pid>` is the app process id). Expect `snapshot.json`, `samples.jsonl` and `events.jsonl`.
4. Run the poller: `python3 -I tools/telemetry_poll.py <user-data-dir>`. Check the digest output and exit code 0 (exit 1 = stale/missing, exit 2 = critical alert raised).
5. Trigger a manual capture via Help -> Performance -> Capture diagnostics. Check that `diag/` appears under `telemetry-<pid>/` and that the `events.jsonl` stream contains a `diag_captured` event.
6. Forced leak simulation: NOT YET AUTOMATED. There is no debug hook for forcing a leak (searched the codebase: no `simulat`/`debugLeak`/`leakTest`/`forceLeak`). The `LEAK_SUSPECT` step is therefore deferred: the owner must decide whether a debug-only action is wanted. Do not invent a hook; until one exists, this step cannot be run.

## Notes

- Steps 1-5 are fully manual. Step 6 is intentionally not automated.
