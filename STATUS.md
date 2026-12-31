# Development notes

GitHub records December 30, 2026 (UTC) as the creation date of this repository. Earlier commit dates include reconstructed milestones and cannot establish the original development timeline. For example, the [version of SPEC.md recorded on 2025-02-07](https://github.com/MohitDesabathina/paystream/blob/5364384f4223faa8e681abb15216ec09b30b336d/SPEC.md) contains a reference to 2026-12-29.

Earlier work logs refer to “Agent 2.” The [documentation change](https://github.com/MohitDesabathina/paystream/commit/c496f0f54701487ae56b770efb1c736b72be945c) preserves the original wording in its diff. That label does not identify the author of individual code changes.

OpenAI Codex assisted with documentation and CI configuration. See the [workflow](.github/workflows/ci.yml) for the checks it runs and [GitHub Actions](https://github.com/MohitDesabathina/paystream/actions/workflows/ci.yml) for results by commit. The [benchmark notes](BENCHMARK.md) describe the available measurements.

## Historical log

The entries below retain the original build notes. Pending tasks, local paths and packaging results reflect those runs. Some referenced files are outside this repository. Follow the [README](README.md) for current instructions.

# IMPLEMENTING | New app. Scope and acceptance criteria recorded. Next initialize embedded services.
Maven -Dfull=true test exit 0 8/8 in 53.319s. Kafka consumer received 2 ordered events. Kafka testkit cleanup AccessDeniedException on checkpoint retained in evidence/ledger.log. Next packaged startup.
Probe exit 0 two launches 17.408 and 11.878s net 5811 cents with 5 payments. Inspected both themes. OSV flagged Snappy and LZ4. Updated to 1.1.10.13 and 1.17.1, Maven -Dfull=true verify exit 0 9/9 52.361s. Reaudit 4 cache flags remaining. Next clean packaging.
 
## VERIFYING | independent audit pending
pwsh -File release.ps1 exit 0 .release/72fd1ad. setup.bat offline 19.140s 823 verified, fast 29.573s 7 passed 2 skipped, full 39.516s 9 passed, launcher 30.563s both launches and repeated key verified. All exit 0. node ../../.tools-reverse/keyboard34.cjs exit 0 keyboard charge and focus checks. Windows AccessDeniedException during Kafka checkpoint deletion recurred, no loss of PostgreSQL state. No cleanup attempted.
Audit source-1.zip SHA256 19107522BD332E5CC11BC3DFB40066ADFAE1828F9188623A5210D82C27A24D05 identical second build. Manifest SHA256 7D6CFED419E5DAFF073B39B3E439A09D81F1ED7CA4B616DAE2CA25C2FDF8F5FA unchanged. Only this log appended since packaging. Review shutdown, dependency findings and pending Docker, corruption and Mac checks.
The original ZIPs and TRANSFER.sha256 predate these changes.
