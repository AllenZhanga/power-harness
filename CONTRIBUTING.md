# Contributing to PowerHarness

Thank you for your interest in contributing to **PowerHarness**! Please take two minutes to review these guidelines before opening an Issue or Pull Request.

## Development Environment

- **Backend**: Java 21, Maven 3.9+
- **Frontend**: Node.js 22+ (`iris-console` uses Vue 3.5 + TypeScript)
- **Runtime Dependencies**: Docker (MySQL 5.7/8.0 and Redis 7)

To run the full stack locally without installing JDK, Maven, or Node.js on your host:

```bash
docker compose -f compose.quickstart.yaml up -d --build
python3 scripts/demo-harness.py --cleanup
```

For Linux x86_64 local toolchain initialization scripts, see [Deployment Guide](docs/deployment.md).

## Engineering & Design Principles

1. **Keep the Core Minimal**: [AgentRuntime](iris-core/src/main/java/dev/iris/core/AgentRuntime.java) must remain domain-agnostic and concise. **Do not hardcode industry-specific schemas, business forms, or fixed workflow graphs into the core runtime**; express domain logic through Tools, Skills, and declarative contracts.
2. **Respect Open Core Boundaries**: This repository is the **Apache-2.0 Community Edition** (`IRIS_EDITION=lite` only, enforced by [Edition](iris-identity/src/main/java/dev/iris/identity/Edition.java)). Do not introduce enterprise-only dependencies (OIDC SSO, multi-tenant provisioning, org RBAC) into Community modules.
3. **Test Hygiene**: Keep tests isolated with disposable data and clean up temporary resources after execution. Never commit `.secrets/`, `.env`, `.run/`, or build artifacts.

## Verification Checklist

Run the checks relevant to your changes before submitting a PR:

```bash
# 1. Console type check and production build
npm ci --prefix iris-console && npm run build --prefix iris-console

# 2. Backend unit tests (edition boundary, model adapters, core runtime)
mvn -B -pl iris-identity,iris-model-adapters,iris-core -am test

# 3. Verify zero broken relative links across markdown files
python3 - <<'EOF'
import pathlib, re
for md in [*pathlib.Path(".").glob("*.md"), *pathlib.Path("docs").glob("*.md")]:
    text = re.sub(r"```.*?```", "", md.read_text(encoding="utf-8"), flags=re.S)
    for target, _ in re.findall(r'(?:href="|src="|\]\()([^)"#\s]+)(#[^)"]+)?', text):
        if target.startswith(("http://", "https://", "mailto:")) or not target:
            continue
        assert (md.parent / target).resolve().exists(), f"{md}: missing {target}"
print("All markdown links verified.")
EOF
```

## Pull Request Process

1. Fork the repository and create a feature branch from `main`.
2. Keep commits focused on a single concern with clear English commit messages.
3. Include a summary of your changes and the verification commands you ran in your PR description.
