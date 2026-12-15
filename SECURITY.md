# Security Policy

**PowerHarness** treats runtime security as a first-class invariant — especially prompt-injection isolation, tool execution authority boundaries, and credential protection.

## Core Security Invariants

- **Strict Data vs. Instruction Separation**: User messages, tool outputs, retrieved knowledge chunks, and memory facts are injected strictly as `user` payloads — never interpolated into `system` instructions.
- **Frozen Execution Context**: Caller-supplied `execution_context` is persisted on each `iris_action` record and passed directly to Java SPI / HTTPS / `caller` executors, **never entering the LLM context window**.
- **Write-Operation Safeguards**: Database leases, fencing tokens, idempotency keys, `unknown` write barriers, and per-action HITL approvals prevent blind retries and unauthorized writes. Post-guardrail correction rounds are strictly read-only.
- **Credential Protection**: Model API keys and external tool credentials are referenced via `secret_ref` or encrypted at rest in MySQL and are never echoed in logs, traces, or API responses.

## Reporting a Vulnerability

If you discover a security vulnerability in PowerHarness (e.g., authorization bypass, prompt-injection escalation, credential exposure, or SSRF), **please do not open a public GitHub Issue**.

Instead, please report it privately via **GitHub Security Advisories** ("Report a vulnerability" under the Security tab of this repository) with:

- Vulnerability class and affected module, endpoint, or configuration
- Minimal reproduction steps or proof-of-concept
- Impact assessment and suggested remediation (if available)

We will acknowledge receipt promptly and coordinate a fix before public disclosure.
