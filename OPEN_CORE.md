# PowerHarness Open Core Boundaries

PowerHarness follows an **Open Core** model. This public repository ships **PowerHarness Community Edition** under the [Apache-2.0 License](LICENSE), with commercial enterprise features physically isolated and excluded from the open-source codebase.

> Compatibility note: To ensure existing deployments and database schemas upgrade without migration friction, underlying Java packages (`dev.iris.*`), module directories (`iris-*`), database table prefixes (`iris_*`), and environment variables (`IRIS_*`) retain their original namespaces.

---

## 1. Community Edition (Apache-2.0 — This Repository)

PowerHarness Community Edition runs in single-tenant `lite` mode ([Edition](iris-identity/src/main/java/dev/iris/identity/Edition.java)) and includes the complete enterprise-grade Agent runtime and Web console:

| Capability | Core Modules / Entry Points | Description |
| --- | --- | --- |
| **Autonomous Execution Core** | [AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java) · [OutputContract](iris-core/src/main/java/dev/iris/core/OutputContract.java) | Minimal tool-calling loop, text / JSON Schema delivery, SSE streaming & disconnect continuation |
| **Durable Execution & Leases** | [RunExecution](iris-server/src/main/java/dev/iris/server/RunExecution.java) · [RunLease](iris-server/src/main/java/dev/iris/server/RunLease.java) | DB leases, fencing tokens, checkpoint recovery, idempotency keys & lease sweepers |
| **Tool Contracts & HITL Approvals** | [RunTools](iris-server/src/main/java/dev/iris/server/RunTools.java) · [ToolContract](iris-server/src/main/java/dev/iris/server/ToolContract.java) · [ActionApprovals](iris-server/src/main/java/dev/iris/server/ActionApprovals.java) | Java SPI / HTTPS / `caller` tools, business outcome contracts, `unknown` write barrier, per-action approvals (releasing session slot while awaiting approval) |
| **Memory, Tasks & Guardrails** | [SessionFacts](iris-server/src/main/java/dev/iris/server/SessionFacts.java) · [SessionTasks](iris-server/src/main/java/dev/iris/server/SessionTasks.java) · [ReplyGuardrail](iris-server/src/main/java/dev/iris/server/ReplyGuardrail.java) | Multi-participant isolation, `depends_on` transitive invalidation, source grounding, independent guardrail & SHA-256 evidence check, single read-only correction |
| **Embedded Hybrid RAG** | [LuceneKnowledgeIndex](iris-knowledge/src/main/java/dev/iris/knowledge/LuceneKnowledgeIndex.java) · [KnowledgeService](iris-knowledge/src/main/java/dev/iris/knowledge/KnowledgeService.java) | In-process Apache Lucene 10 (CJK full-text + exact identifiers + KNN vectors + RRF + Rerank), per-library prefetch & active-revision read-back |
| **Skills & Multimodal** | [SkillLoader](iris-skills/src/main/java/dev/iris/skills/SkillLoader.java) · [MediaService](iris-server/src/main/java/dev/iris/server/MediaService.java) | `SKILL.md` ZIP import, paginated references, bundled test cases, vision inputs & file ASR |
| **Console & Single-Tenant IAM** | [iris-console](iris-console) · [ConfigService](iris-server/src/main/java/dev/iris/server/ConfigService.java) · [IdentityController](iris-server/src/main/java/dev/iris/server/IdentityController.java) | Immutable versioned configs, workbench debugging, timeline trace, tool simulation, single-tenant members/roles & audit log |

---

## 2. PowerHarness Enterprise (Commercial — Excluded from This Repository)

The following capabilities are physically excluded from this Community repository and provided only in **PowerHarness Enterprise**:

| Capability | Boundary Enforcement in Community Edition |
| --- | --- |
| **Multi-Tenant Isolation & Provisioning** | `Edition.multiTenantEnabled()` is locked to `false`; `POST /admin/v1/iam/tenants` and `PATCH /admin/v1/iam/tenants/{id}` return `403 ENTERPRISE_FEATURE_REQUIRED`. |
| **Organizational Hierarchy & Group RBAC** | `Edition.organizationEnabled()` is locked to `false`; department trees, user groups, and transitive org role inheritance are removed from `TenantDirectory` (`403 ENTERPRISE_FEATURE_REQUIRED`). |
| **Enterprise OIDC / SSO** | `spring-security-oauth2-jose` dependency and `OidcLogin` controller are excluded; `/admin/v1/auth/oidc/options` reports `enabled: false`; OIDC subject bindings are rejected (`403 ENTERPRISE_FEATURE_REQUIRED`). |
| **SaaS Quotas, Rate Tiers & Enterprise Quality Center** | SaaS default RPM overrides, commercial tenant quota billing updates, and cross-version batch quality suites are excluded. |

You can inspect active runtime edition flags via `POST /admin/v1/auth/login` or `GET /admin/v1/auth/session` (`edition` and `features` fields).
