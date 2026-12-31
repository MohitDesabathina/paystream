# Three-way reconciliation

Windows 11, Intel Core i5-12500T, Temurin 21.0.13.1+2. LedgerTest.benchmark inserts 5,000 captures across 100 synthetic merchants. It compares the ledger to two previously exported matching files. Timing includes fresh PostgreSQL ledger export, parsing and comparison. Excludes HTTP and browser file selection. Five warmups then 50 samples. Nearest-rank p50 91.9257 ms, p95 119.7567 ms, p99 197.4566 ms. New runs write nanoseconds to `target/latency.csv`. Small mismatch cases tested separately.

## Reproduce locally

After setup, run `verify.bat full` in the project root on Windows. The CSV is generated locally. The original run’s `evidence/latency.csv` is absent from this checkout, so the reported figures are historical and cannot be recomputed from the repository alone. To check a new run, sort the nanoseconds, select one-based ranks `ceil(n × p / 100)` for p = 50, 95 and 99, and divide by 1,000,000 for milliseconds.
