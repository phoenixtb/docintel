# Pinned versions

The versions the repository builds and runs with today. Changing one is its own PR, except where a
PR introduces the dependency. Python images install exactly what each service's `uv.lock` pins
([ADR-0002](adr/0002-python-images-from-lockfiles.md)), apart from the hardware-specific torch
family. The web UI pins through `package-lock.json`. This table lists the anchors.

## Languages and build

| Item | Version | Where |
|---|---|---|
| Java (toolchain, runtime images) | 21 (`eclipse-temurin:21-*-alpine`) | `services/*/build.gradle.kts`, `lib/docintel-identity-kotlin/build.gradle.kts`, Dockerfiles |
| Kotlin | 1.9.25 | `services/*/build.gradle.kts`, `lib/docintel-identity-kotlin/build.gradle.kts` |
| Gradle wrapper | 8.11.1 | `gradle/wrapper/gradle-wrapper.properties` in each service and in `lib/docintel-identity-kotlin` |
| Python | 3.14 (images `python:3.14-slim`; `python:3.14-alpine` for the Zitadel actions target) | `requires-python = ">=3.14"` in every `pyproject.toml`, Dockerfiles, `.python-version`, CI |
| Node (web UI build) | 22 (`node:22-alpine`) | `services/web-ui/Dockerfile` |
| LMForge (host) | ≥ 0.3.0 with rerank `score_type: "probability"` | rag-service reranker ([contract](contracts/reranker.md)); older versions make every rerank call degraded |
| uv | 0.12.22 | Python Dockerfiles (`ghcr.io/astral-sh/uv:0.12.22`), CI `python-locks` |
| torch (images) | 2.11.0 (`TORCH_VERSION`, CPU by default) | Python Dockerfiles; locks pin 2.12.1, which is not used in images |

Gradle 8.11.1 does not start on JDK 25 or newer: run `./gradlew` with a JDK 21 `JAVA_HOME`.

## Frameworks and libraries

| Item | Version | Where |
|---|---|---|
| Spring Boot | 3.5.16 | Kotlin services. The last release of the 3.5 line (June 2026); the maintained line is 4.x |
| Spring Cloud (BOM) | 2025.0.3 | api-gateway — Spring Cloud Gateway 4.3.5 |
| OpenTelemetry Python: `opentelemetry-sdk`, `opentelemetry-exporter-otlp-proto-http` / `opentelemetry-instrumentation-fastapi`, `-httpx` | 1.46.2 / 0.67b2 | `docintel-common[otel]`, taken by the four Python services |
| ArchUnit (`archunit-junit5`) | 1.4.1 | test scope of the three Kotlin services: `ArchitectureTest` |
| Micrometer Tracing / OpenTelemetry SDK | 1.5.12 / 1.49.0 (Spring Boot BOM) | the three Kotlin services: `micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp` |
| Tomcat / Netty / Jackson (BOM) | 10.1.63 / 4.1.142.Final / 2.21.10 | Kotlin services: `extra["…version"]` in each `build.gradle.kts`, ahead of what Spring Boot 3.5.16 manages (Tomcat: document-service, admin-service) |
| PostgreSQL JDBC / HttpCore 5 / HttpClient 5 | 42.7.15 / 5.4.4 / 5.6.6 | document-service, admin-service — same mechanism (HttpClient 5: the AWS SDK's S3 client asks for 5.6, Boot 3.5.16 manages 5.5) |
| Bouncy Castle (`bcprov-jdk18on`) | 1.87 | api-gateway — dependency constraint (not managed by Spring Boot) |
| springdoc-openapi | 2.8.9 | document-service, admin-service |
| AWS SDK for Java v2 (BOM) | 2.55.11 | document-service, admin-service — `s3`, `apache-client` |
| Testcontainers (Java) | 1.21.4 | document-service, admin-service tests (first line with Docker Engine 29 API support) |
| MockK / springmockk | 1.13.13 / 4.0.2 | Kotlin tests |
| Nimbus JOSE + JWT | 9.37.4 | `lib/docintel-identity-kotlin` (identity and service tokens), and through it document-service and admin-service; api-gateway gets the 9.37 line through `spring-security-oauth2-jose` |
| Spring Security OAuth2 Client / Spring Session Data Redis | 6.5.11 / 3.5.7 (Boot BOM) | api-gateway — browser sign-in and the session store ([ADR-0011](adr/0011-browser-session-at-the-gateway.md)) |
| boto3 | ≥ 1.43.108 (lock: 1.43.108) | `docintel-common[s3]` |
| PyJWT (with `cryptography`) | ≥ 2.15.1 (lock: 2.15.1) | `docintel-common` (identity token verification) |
| testcontainers (Python) | ≥ 4.15.0 | `docintel-common[dev]`, `rag-service[dev]` |
| SvelteKit / Svelte | ^2 / ^5 | `services/web-ui/package.json` |
| Vite / `@sveltejs/vite-plugin-svelte` | ^8.4.4 / ^7.3.3 | `services/web-ui/package.json` — needs Node 22.12 or newer (the image builds on `node:22-alpine`) |
| DOMPurify / marked | ^3.5.1 / ^17.0.3 (lock: 3.5.1 / 17.0.3) | web UI: an answer's Markdown to sanitised HTML (`src/lib/markdown.ts`) |
| Playwright (`@playwright/test`) | 1.66.0 (exact) | web UI e2e; first line checked to ship browsers for Ubuntu 26.04, the `ubuntu-latest` runner image |

## Container images (compose and tests)

| Image | Tag | Used by |
|---|---|---|
| `versity/versitygw` | v1.8.0 | `object-store` service and object-store integration tests, kept equal by `scripts/check-image-pins.sh` |
| `curlimages/curl` | 8.22.0 | `object-store-init` |
| `debian` | 13-slim | `scripts/backup.sh` (GNU tar with xattrs) |
| `postgres` | 18.1-trixie (compose), 15-alpine (Kotlin tests) | |
| `redis` | 7.4.0-alpine | compose, document-service tests |
| `qdrant/qdrant` | v1.20.4 | compose and the Qdrant tests of docintel-common, rag-service and ingestion-service, kept equal by `scripts/check-image-pins.sh`. The tag appears twice in compose: the image and `QDRANT_VERSION`, which the storage check compares with the volume's record. An existing volume is upgraded one minor at a time: `scripts/upgrade-qdrant.sh` |
| `qdrant-client` | ≥ 1.20.1 (lock: 1.20.1) | `docintel-common[qdrant]`, rag-service, ingestion-service |
| `haystack-ai` | ≥ 3.6.0, < 4 (lock: 3.6.0) | rag-service, ingestion-service |
| `qdrant-haystack` | ≥ 15.0.1 (lock: 15.0.1) | rag-service, ingestion-service |
| `transformers` / `huggingface-hub` | ≥ 5.25.0 (locks: 5.27.1 / 2.8.0) | ingestion-service, `docintel-common[ml]`; 5.25.0 fixes CVE-2026-145808 and needs huggingface-hub 2.x |
| `fastembed-haystack` / `docling-haystack` | ≥ 3.0.1 / ≥ 3.0.0 (locks: 3.0.1 / 3.0.0) | ingestion-service |
| `openai` (Python SDK) | ≥ 3.74.1 (lock: 3.74.1) in rag-service and ingestion-service; 2.53.0 in `tests/integration` | Used through Haystack's OpenAI components and LiteLLM. The harness stays on 2.x: `ragas` 0.4.3 needs a `langchain-openai` that excludes SDK 3 |
| `clickhouse/clickhouse-server` | 26.3.80.13 (LTS) | compose and the ClickHouse tests of analytics-service-py, kept equal by `scripts/check-image-pins.sh`. Not 26.8 LTS: it reads the bare millisecond integers Langfuse 3 sends as seconds and stores the year 9999 (runbook, gotchas). Not checked with server 4, whose own compose file runs 26.3. An existing volume: back it up first, the upgrade cannot be undone |
| `ghcr.io/zitadel/zitadel`, `zitadel-login` | v4.12.1 | compose |
| `langfuse/langfuse` / `langfuse-worker` | 4.101.0 | compose; always one version, `tests/scripts/test_compose_langfuse_versions.py`. Needs ClickHouse ≥ 25.12 and project keys that begin with `pk-lf-` and `sk-lf-`. From server 3: runbook |
| `langfuse` (Python SDK) | ≥ 5.3, < 6 (lock: 5.3.0) | rag-service. Requires Langfuse server ≥ 4.59 |
| `openpolicyagent/opa` | 0.70.0-static | compose |
| `traefik` | v3.6.8 | compose |
| `prom/prometheus` / `grafana/grafana` | v3.2.1 / 11.4.0 | compose |
| `grafana-clickhouse-datasource` (Grafana plugin) | 4.26.0 | compose (`GF_INSTALL_PLUGINS`); Grafana downloads it at a start that does not find this version on its volume |
| `grafana/tempo` | 3.1.2 | compose: the trace store (ADR-0013) |
| `prom/alertmanager` | v0.35.1 | compose: alert grouping and delivery; its `amtool` checks the configuration and the routes in CI |
| `binwiederhier/ntfy` | v2.38.4 | compose: where alerts are delivered (ADR-0018); started with `config/ntfy/server.yml` in CI (`scripts/check-alert-rules.sh`). Uses the built-in `alertmanager` template and config-declared users, ACLs and tokens |
| `aquasec/trivy` | 0.77.0 (by digest) | `scripts/scan-vulnerabilities.sh`: the vulnerability gate, locally and in CI |

## Models baked into images

Downloaded at build time at these commits; the services run with `HF_HUB_OFFLINE=1` and load
nothing else. Docling's own OCR models (RapidOCR) are not baked: OCR runs in the page router, and
ingestion-service refuses to start with `DOCLING_DO_OCR=true` or `INGESTION_USE_PAGE_ROUTING=false`.
A new revision: change it in the bake script, rebuild, run the retrieval check.

| Model (Hugging Face) | Revision | Image, folder, and use |
|---|---|---|
| `google-bert/bert-base-uncased` (tokenizer only) | `86b5e0934494bd15c9632b12f734a8a67f723594` | ingestion-service `/opt/models/bert-base-uncased`: TokenAwareSplitter counts the embedding model's tokens (`services/ingestion-service/docker/bake_models.py`) |
| `sentence-transformers/all-MiniLM-L6-v2` (tokenizer only) | `1110a243fdf4706b3f48f1d95db1a4f5529b4d41` | ingestion-service, Docling's artifacts folder: HybridChunker's default tokenizer and its 254-token limit |
| `MoritzLaurer/deberta-v3-base-zeroshot-v1.1-all-33` (safetensors) | `613e8c52c33e2bc0677ada4ad760f693e5e0f581` | ingestion-service `/opt/models/deberta-v3-base-zeroshot-v1.1-all-33`: domain classification (`docintel_common.domain`) |
| `Qdrant/bm25` | `22b8d2af71a76161e18dd432d2cee0eefa66e412` | ingestion-service and rag-service `/opt/models/fastembed`: sparse vectors of documents and queries, the same commit on both sides (`tests/scripts/test_baked_models.py`); fastembed cannot take a commit, so the build fails when the repository moved on |
| `docling-project/docling-layout-heron` | `8f39ad3c0b4c58e9c2d2c84a38465abf757272d8` | ingestion-service `/opt/models/docling`: Docling's layout model (docling 2.159.1 itself asks for `main`) |
| `docling-project/docling-layout-heron-onnx` | `40bde044036bb181c130ddf6c51792187268748f` | ingestion-service `/opt/models/docling`: the same layout model for the ONNX engine (docling asks for `main`) |
| `docling-project/docling-models` | `fc0f2d45e2218ea24bce5045f58a389aed16dc23` | ingestion-service `/opt/models/docling`: TableFormer (docling asks for tag `v2.3.0`); `services/ingestion-service/tests/test_baked_docling_models.py` fails when a docling upgrade asks for other repositories or revisions |
