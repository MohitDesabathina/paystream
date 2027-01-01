# PayStream

Simulate charges, delayed callbacks and partial refunds against a PostgreSQL ledger. Reconcile the ledger with synthetic acquirer and bank files to locate missing or inconsistent postings.

[Implementation](src/main/java/pay/Payments.java) · [Tests](src/test/java/pay/ReviewTest.java) · [Architecture](ARCHITECTURE.md) · [Benchmark](BENCHMARK.md) · [CI runs](https://github.com/MohitDesabathina/paystream/actions/workflows/ci.yml)

[Regression test](https://github.com/MohitDesabathina/paystream/blob/5c43f60220d4b79933b093b64ad29eca4e0cc540/src/test/java/pay/ReviewTest.java#L66) · The test submits release and rejection decisions for one payment to a two-thread pool. One succeeds and the other reports a conflict.

> **Project history.** Published on GitHub in December 2026. The commit history includes reconstructed milestones. [Development notes](STATUS.md) explain the dates and the scope of the tests.

Synthetic payments only. No customer details, actual money, real payment gateway or PCI assurance. Local single-user simulator with unauthenticated embedded services. Use a trusted machine.

Set JAVA_HOME to Temurin 21.0.13.1+2. Run setup.bat then run.bat. Open the Tomcat loopback port and stop with Ctrl+C. For offline setup restore .runtime/m.zip and locked .runtime/repo files before setup.bat offline. verify.bat fast checks PostgreSQL, verify.bat full adds Kafka and reconciliation benchmark. PowerShell 7 and Edge for pwsh -File release.ps1. On macOS use sh setup.sh, sh run.sh and sh verify.sh fast or full. Mac not runtime-verified. Native Apple silicon and Docker mode pending.

Enter a shop-1 to shop-9999 test merchant and positive USD cents. TIMEOUT simulates a confirmed non-capture then fallback. UNCERTAIN posts at the acquirer without a callback. Compare files to see the exception, resolve and compare again. DUPLICATE delivers capture twice. Amounts above 500000 cents or the sixth request per minute are held. Holds are terminal. Refund any captured balance using the row action.

CSV exports have columns operation,cents with canonical UUID and signed integer. Use files from this lab only. Up to 8 MB per input. For a consistent comparison pause submissions. An interrupted response can be retried using the same API key. Reloading the browser may discard unsent attempt state. Check activity before retrying.

## Held payment review
In this synthetic simulator, filter HELD rows and review the rule before choosing RELEASE or REJECT. POST /api/{id}/review takes key, reason, decision and expectedVersion. A release may still be pending or declined. Refunds accept expectedVersion. Retry uncertain requests with the same UUID. POST /api/settlement compares acquirer and bank CSV with ledger operations. Equal net totals alone cannot establish a match.
