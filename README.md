<p align="center">
  <img src="iris-console/public/brand/iris-mark.png" width="76" height="76" alt="PowerHarness">
</p>

<h1 align="center">PowerHarness</h1>

<p align="center">
  <strong>Self-Hosted Transactional AI Agent Runtime — Harness the Power of LLMs</strong><br>
  <sub>Minimal Autonomous Core · Strict Harness Contracts · Durable Execution · Java 21 / Spring Boot / Vue 3</sub>
</p>

<p align="center">
  <a href="https://github.com/AllenZhanga/power-harness/actions/workflows/ci.yml"><img src="https://github.com/AllenZhanga/power-harness/actions/workflows/ci.yml/badge.svg" alt="CI"></a>
  <img src="https://img.shields.io/badge/License-Apache_2.0-blue?style=flat-square" alt="Apache 2.0 License">
  <img src="https://img.shields.io/badge/Edition-Community_Core-059669?style=flat-square" alt="Community Core">
  <img src="https://img.shields.io/badge/Java-21-orange?style=flat-square" alt="Java 21">
  <img src="https://img.shields.io/badge/Spring_Boot-3.5-brightgreen?style=flat-square" alt="Spring Boot 3.5">
  <img src="https://img.shields.io/badge/Vue-3.5_+_TS-42b883?style=flat-square" alt="Vue 3.5">
  <img src="https://img.shields.io/badge/RAG-Embedded_Lucene_10-0ea5e9?style=flat-square" alt="Embedded Lucene">
  <img src="https://img.shields.io/badge/Models-OpenAI_Compatible-6f42c1?style=flat-square" alt="OpenAI Compatible">
</p>

<p align="center">
  <strong>English</strong> · <a href="README_ZH.md">中文</a>
</p>

<p align="center">
  <a href="#why-powerharness">Why PowerHarness</a> ·
  <a href="#core-capabilities">Capabilities</a> ·
  <a href="#how-it-works">Architecture</a> ·
  <a href="#30-second-quickstart--demo">Quickstart</a> ·
  <a href="#extensibility--integration">Extensibility</a> ·
  <a href="OPEN_CORE.md">Open Core</a> ·
  <a href="docs/api-guide.md">API Docs</a> ·
  <a href="docs/product-roadmap.md">Roadmap</a>
</p>

---

**Stop fighting LLMs with 100-node brittle flowcharts.**

Next-generation enterprise AI Agents are neither rigid state machines nor unconstrained chat demos — they are **an autonomous LLM decision loop wrapped in a production-grade engineering Harness**.

**PowerHarness** provides a unified Agent runtime and Web console for business applications: your backend simply submits messages, while PowerHarness handles context assembly, verifiable tasks and memory, tool scheduling, knowledge retrieval, permission isolation, and checkpointed durable execution with human-in-the-loop approvals.

> **Open Core Edition Notice**: This repository contains **PowerHarness Community Edition** ([Apache-2.0](LICENSE), single-tenant `lite` mode). Commercial enterprise capabilities — multi-tenant isolation, organizational hierarchy RBAC, OIDC SSO, and SaaS quota billing — are physically excluded from this repository and belong to PowerHarness Enterprise (see [OPEN_CORE.md](OPEN_CORE.md)). Underlying packages and config variables retain `dev.iris` / `iris-*` / `IRIS_*` namespaces for zero-migration upgrade compatibility.

## Why PowerHarness?

When deploying AI Agents into customer support, insurance claims, finance, or internal enterprise operations, the hard part is never "calling an LLM." The hard parts are **mid-conversation corrections, preventing duplicate writes when external APIs time out, blocking hallucinated/mismatched tool data, and keeping strict security and audit boundaries**.

| Dimension | Flowchart / DAG Builders | Raw LLM Calls / Lightweight Frameworks | **PowerHarness (Autonomous Core + Strict Harness)** |
| --- | --- | --- | --- |
| **Multi-Turn Adaptability** | Breaks when users backtrack, correct facts, or digress | Relies on fragile prompts; state drifts over turns | **Minimal autonomous loop** + declarative tasks & verifiable memory |
| **Write-Operation Safety** | Ad-hoc per-node code; no unified transaction model | Risk of hallucinated writes or blind retries | **DB leases + checkpoints + `unknown` write barrier + per-action approval** |
| **Result Grounding** | HTTP 200 is often mistaken for business success | Models cite mismatched records or stale facts | **ToolContract outcomes** + mismatch blocking + **optional SHA-256 evidence guardrail** |
| **Security & Isolation** | Credentials and rules often leak into prompts | Prompt injection can trigger unauthorized actions | External data injected strictly as `user`; `execution_context` **never enters model context** |
| **Production Readiness** | Small rule changes force flowchart rewrites | Lacks versioning, quotas, replay, and evaluations | **Immutable config versions + embedded Lucene RAG + audit trail + simulation** |

> PowerHarness's core execution loop ([AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java)) is ~60 lines of Java — delegating reasoning to the model while enforcing safety, idempotency, contracts, recovery, and observability in the runtime.

## Core Capabilities

- **Durable Execution & Checkpoint Recovery**
  Database-backed leases, fencing tokens, checkpoints, and idempotency keys enable seamless crash and pause recovery. One unified endpoint supports blocking waits, async submission, and SSE streaming (continuing server-side if the client disconnects). When a write operation's outcome is uncertain, an `unknown` barrier pauses conflicting writes until verified.
- **Transactional Tooling & Per-Action HITL Approval**
  Supports **Java SPI**, **HTTPS**, and **`caller`** (client-side execution with local credentials and result callback). `ToolContract` decouples transport status from business outcomes (`completed` / `accepted` / `rejected` / `unknown` with receipts) and blocks mismatched read results via `matches`. Sensitive write actions support per-action approval and **automatically release the session execution slot while awaiting approval**, so concurrent user inquiries are never blocked.
- **Declarative Tasks & Verifiable Multi-Participant Memory**
  Natively isolates facts per participant (`case` vs individual `sender_id`). Facts carry versions, TTLs, **`depends_on` transitive invalidation** (e.g., correcting a device model automatically invalidates derived conclusions), and strict source grounding against message text or read-tool JSON pointers. Paired with Skill `collection` rules, PowerHarness dynamically computes known vs. needed fields without rigid form trees.
- **Zero-Ops Embedded Hybrid RAG & Evidence Guardrail**
  Embeds Apache Lucene 10 directly in-process, combining **CJK full-text search, exact identifier recall, KNN vectors, RRF fusion, and external reranking**, plus per-library prefetch and full-chunk read-back of active revisions. An optional independent guardrail model reviews replies prior to delivery, verifies SHA-256 evidence snapshots inside the commit transaction, and allows at most one **read-only correction** on block.
- **Progressive `SKILL.md` Bundles & Multimodal Input**
  Package domain procedures, boundaries, paginated references, and bundled test cases into standard `SKILL.md` ZIP archives with independent tool grants (no arbitrary script execution by default). Supports OpenAI-compatible Chat Completions, vision inputs, file-based ASR transcription, and JSON Schema structured outputs.
- **Governance, Observability & AgentOps**
  Agents, models, tools, skills, policies, and workspace settings use **immutable versioned publishing** (affecting new sessions only). Config previews share the exact same `RequestComposer` as live runs. Includes full execution timelines, tool simulation, multi-turn assertions, single-factor comparisons, plus single-tenant member roles and audit logging.

## How It Works

A **Session** retains multi-turn history and freezes its configuration snapshot; each incoming turn creates a **Run**; a single Run can span multiple model rounds and business **Actions**.

```mermaid
flowchart TD
    app["Business App / Channel"] -->|"Message + optional execution_context"| run["PowerHarness Runtime<br/>Checkpoints · Memory · Tasks · Budget · Leases"]
    run -->|"Context + ToolContract + Skills"| model["LLM API (Private / Public)"]
    model -->|"Tool calls"| tools{"Execution & Approval Router"}
    tools -->|"Java SPI / HTTPS"| local["Server-Side Controlled Execution<br/>Contract Check · Idempotency · Unknown Barrier"]
    tools -->|"Embedded Lucene"| rag["Hybrid Retrieval & Chunk Read-Back<br/>Full-Text + Exact ID + Vector + Rerank"]
    tools -->|"caller / Approval Required"| pause["Save Checkpoint & Return needs_action<br/>Release Session Slot While Awaiting Approval"]
    pause -->|"Approve / Claim & Submit Result"| run
    local -->|"Structured Outcome & Receipt"| run
    rag -->|"Active-Revision Evidence"| run
    model -->|"Final Reply / JSON Result"| guard["Output Contract + Optional Evidence Guardrail"]
    guard -->|"completed / needs_input / handoff"| app
```

- **Explicit Lifecycle Boundaries**: `completed` ends the current Run; `needs_input` awaits user clarification; `needs_action` pauses for caller execution, approval, or unknown-write reconciliation and resumes the same Run; `handoff` delivers structured escalation data for human takeover.
- **Lean Infrastructure**: MySQL persists sessions, runs, checkpoints, and config versions; Redis handles rate limiting, hot snapshots, and short-lived events; Apache Lucene indices live on a local persistent directory with no separate vector database required.

## Typical Use Cases

PowerHarness serves as a domain-agnostic enterprise Agent runtime; business master data, channel connectors, and human agent desks stay in your existing systems, Tools, and Skills:

- **After-Sales Support & Ticketing**: Multi-turn diagnostics, model correction, compatibility checks, confirmed ticket creation, and status tracking (see [Multi-Turn Acceptance Baseline](docs/agent-acceptance.md)).
- **Insurance, Finance & Public-Sector Intake**: Guided document/photo collection, eligibility/policy Q&A, completeness checks, and lossless handoff (see [Verification & Contracts](docs/agent-verification.md)).
- **Internal Enterprise Assistants (IT / HR / Admin / Finance)**: Policy retrieval, multi-field intake, and approval-gated write actions.
- **Multi-Participant Group Collaboration**: Isolates memory and tasks by `sender_id` while coordinating shared case facts in one session.

## 30-Second Quickstart & Demo

No local JDK, Maven, or Node.js required — only Docker (supports **macOS Apple Silicon / Intel** and **Linux**) and Python 3. Run a full 4-act Harness demo with **zero external LLM API keys**:

```bash
# Option A: Pull prebuilt multi-arch image from GHCR (ghcr.io/allenzhanga/power-harness:latest)
docker compose -f compose.quickstart.yaml up -d

# Option B: Or build locally from source via multi-stage Dockerfile
docker compose -f compose.quickstart.yaml up -d --build

# Run the zero-key 4-act end-to-end demo:
#   Act 1: Initial X200 report -> writes memory, creates task, queries docs
#   Act 2: User corrects model to X300 -> ToolContract blocks mismatched X200 doc (INAPPLICABLE_RESULT)
#   Act 3: Ticket creation pauses for per-action approval while releasing session slot for concurrent Q&A
#   Act 4: Independent approver key approves -> Run resumes from checkpoint and creates persistent receipt
python3 scripts/demo-harness.py
```

Open the [Web Console](http://localhost:8080/console/) to inspect the full execution timeline (default tenant `default`, username `admin`):

```bash
# Retrieve auto-generated demo credentials
docker compose -f compose.quickstart.yaml exec iris cat /run/secrets/admin-password
docker compose -f compose.quickstart.yaml exec iris cat /run/secrets/iris-api-key

# Clean up demo app/keys or tear down the entire quickstart stack
python3 scripts/demo-harness.py --cleanup
docker compose -f compose.quickstart.yaml down -v
```

> For **Linux x86_64** local toolchain setup or production/K8s deployments, see [Quickstart Guide](docs/quickstart.md) and [Deployment Guide](docs/deployment.md).

## Extensibility & Integration

| Goal | Mechanism | Docs |
| --- | --- | --- |
| Connect Private / Self-Hosted LLMs | OpenAI-compatible endpoints, model IDs, `secret_ref`, allowlists & private CA | [Private Models & Context](docs/private-model-and-tool-context.md) |
| Integrate Existing HTTP APIs | HTTPS tool endpoints, input/output schemas & `ToolContract` rules | [HTTPS Tools](docs/extensions.md#http-工具) |
| Client-Side Execution & Approvals | `caller` action claim/callback or per-action write approvals | [External Actions & Approval](docs/api-guide.md#工具执行与外部动作) |
| High-Performance Local Java Tools | Implement [ToolExecutor](iris-spi/src/main/java/dev/iris/spi/ToolExecutor.java) as a Spring Bean | [Java Tools](docs/extensions.md#java-工具) |
| Package Domain Knowledge & SOPs | Embedded Lucene KBs + `SKILL.md` ZIP bundles with references & tests | [Knowledge Base](docs/knowledge.md) · [Agent Config](docs/agent-config-and-api.md) |

## Open Core & Roadmap

PowerHarness follows a **failure-driven, pragmatic Open Core model**:

- **Community Edition (`IRIS_EDITION=lite`, [Apache-2.0](LICENSE) — this repository)**: Full Agent Runtime, durable checkpoints & `unknown` barriers, per-action approvals, verifiable memory & tasks, embedded Lucene hybrid RAG, `SKILL.md` bundles, evidence guardrails, single-tenant console, and simulation/assertion testing.
- **PowerHarness Enterprise (commercial, separate distribution)**: Multi-tenant provisioning & isolation, organizational hierarchy & RBAC, OIDC SSO, SaaS rate/quota billing, and enterprise quality center. See [OPEN_CORE.md](OPEN_CORE.md).
- **Next Priorities**: Real-world production benchmarks with enterprise models, one-click conversion from production errors to regression test suites, context/token cost optimization, and non-blocking async tool callbacks. See [Product Roadmap](docs/product-roadmap.md).

## Development & Docs Navigation

Key entry points in the codebase:

- [AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java) — Core autonomous execution loop
- [RunExecution](iris-server/src/main/java/dev/iris/server/RunExecution.java) — Checkpoints, streaming delivery, guardrails, and bounded correction
- [RunTools](iris-server/src/main/java/dev/iris/server/RunTools.java) — Tool dispatch, contract enforcement, approval pauses, and KB prefetch
- [iris-spi](iris-spi) — Model, tool, and runtime extension interfaces
- [iris-console](iris-console) — Vue 3 + TypeScript Web console

```bash
# Core loop, edition boundary, and model adapter unit tests
source scripts/env.sh
mvn -pl iris-identity,iris-model-adapters,iris-core -am test

# Tasks, evidence review, and knowledge retrieval (ephemeral MySQL container)
./scripts/test-agent-runtime.sh --quality
```

[Quickstart](docs/quickstart.md) · [Open Core](OPEN_CORE.md) · [Deployment](docs/deployment.md) · [Identity](docs/identity.md) · [Acceptance Report](docs/agent-acceptance.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)
