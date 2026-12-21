# DocIntel

A multi-tenant document question-answering system (RAG) that runs entirely on one machine: upload
documents, ask questions, get answers with citations, with tenants isolated from each other and
every model served locally.

It is the companion system for Part 2B of the series
[AI: Through an Architect's Lens](https://pub.titasbiswas.com/series/ai-architects-lens/). It is a
reference implementation for study, not a hardened product: read [Known limitations](#known-limitations)
before exposing it to a network you do not control.

## What it does

- **Ingestion**: PDF, DOCX, DOC, TXT, CSV, MD, RTF and ODT. Layout-aware parsing and chunking
  (Docling), embeddings into one Qdrant collection per tenant.
- **Retrieval**: dense + sparse hybrid search, cross-encoder reranking, and a relevance gate that
  makes the system say "I don't have that information" instead of answering from weak context.
- **Answers**: streamed over SSE with source citations; a semantic cache for repeated questions.
- **Tenancy**: Zitadel issues the tokens, the gateway turns them into a signed internal identity,
  OPA authorises each route, PostgreSQL row-level security and per-tenant buckets and collections
  hold the data apart.
- **Local models**: generation, embeddings and reranking are served by an OpenAI-compatible
  runtime on the host ([LMForge](https://github.com/phoenixtb/lmforge) by default; Ollama and vLLM are alternatives).
  No cloud API key is needed.
- **Observability**: JSON logs with request and trace ids, request traces in Tempo, Langfuse traces of the query pipeline, Prometheus and Grafana, query analytics
  in ClickHouse.

## Architecture

```mermaid
flowchart LR
  UI[web-ui] -->|REST / SSE| GW[api-gateway]
  IDP[Zitadel] -. JWT .-> GW
  GW -->|allow?| OPA[OPA]
  GW --> DOC[document-service]
  GW --> RAG[rag-service]
  GW --> ADM[admin-service]
  GW --> DL[data-loader]
  GW --> AN[analytics-service]
  DOC <-->|Redis Streams| ING[ingestion-service]
  DL -->|Redis Streams| DOC
  DOC --> PG[(PostgreSQL)]
  DOC --> OS[(S3 object store)]
  ING --> OS
  ING --> Q[(Qdrant)]
  RAG --> Q
  RAG -->|chat, rerank| LLM[LMForge on host]
  ING -->|embed| LLM
  AN --> CH[(ClickHouse)]
```

| Service | Stack | Owns |
|---|---|---|
| `api-gateway` | Kotlin, Spring Cloud Gateway | token validation, identity headers, OPA check, quotas, routing |
| `document-service` | Kotlin, Spring Boot | document records, uploads, deletion |
| `admin-service` | Kotlin, Spring Boot | tenants, users and roles, model settings |
| `ingestion-service` | Python, FastAPI | parsing, chunking, embedding |
| `rag-service` | Python, FastAPI, Haystack components | retrieval, reranking, generation, cache |
| `data-loader` | Python, FastAPI | sample datasets |
| `analytics-service-py` | Python, FastAPI | query and feedback analytics |
| `web-ui` | SvelteKit | chat, documents, admin and insights screens |

How the pieces fit, each flow step by step, and where to look when something fails:
[docs/dev/MENTAL-MODEL.md](docs/dev/MENTAL-MODEL.md).

## Run it

### Requirements

| | |
|---|---|
| Machine | Apple Silicon Mac, or Linux with an NVIDIA GPU. 16 GB RAM is the floor; the containers use about 4–6 GB and the models share the rest |
| Disk | about 5 GB for the three default models, plus the container images |
| Tools | Docker with Compose (Docker Desktop or OrbStack; give the Docker VM 10 GB or more), [OpenTofu](https://opentofu.org), `jq`, `openssl`, `python3` |

### First run

```bash
git clone https://github.com/phoenixtb/docintel.git && cd docintel
./scripts/setup-lmforge.sh    # once: installs LMForge, creates .env with generated secrets, pulls the models
./scripts/start.sh --build    # builds the images, starts everything, provisions Zitadel
```

The first build takes a while (the Python images install torch). When `start.sh` finishes it prints
the URLs and the demo logins. Later starts are `./scripts/start.sh`; add `--build` after code changes.

`./scripts/docintel.sh` is a menu over the same scripts (setup, start, stop, logs, tests, backup).

### Five-minute demo

1. Open <http://localhost:3001> and sign in as `alphaadmin` / `Alphaadmin@123`.
2. **Documents → Load Sample Datasets**, select **HR Policies** and keep the default sample count
   (or upload a PDF of your own). Wait for the documents to reach `COMPLETED`.
3. **Chat**: ask *"What are the consequences of not complying with the code of conduct?"*. The
   answer streams with its sources.
4. Ask something the documents do not cover, such as *"How many days of annual leave am I
   entitled to?"*. The system declines instead of inventing an answer.
5. Sign out, sign in as `betauser` / `Betauser@123` and ask the first question again: tenant
   `beta` has no documents, so nothing from `alpha` comes back.

Demo accounts (created by `start.sh`, for local use only):

| User | Password | Role | Tenant |
|---|---|---|---|
| `diadmin` | `Diadmin@123` | platform admin | platform |
| `alphaadmin` | `Alphaadmin@123` | tenant admin | alpha |
| `alphauser` | `Alphauser@123` | tenant user | alpha |
| `betaadmin` | `Betaadmin@123` | tenant admin | beta |
| `betauser` | `Betauser@123` | tenant user | beta |

### URLs

| What | URL |
|---|---|
| Web UI | <http://localhost:3001> |
| API gateway (REST + SSE) | <http://localhost:8080> |
| Zitadel console | <http://localhost:9095> |
| Langfuse | <http://localhost:3000> (`admin@docintel.local`, password from `.env`) |
| Grafana (dashboards; traces under Explore → Tempo) / Prometheus / Alertmanager | <http://localhost:3002> / <http://localhost:9091> / <http://localhost:9093> |
| Alert notifications (ntfy; also in the ntfy phone app) | <http://localhost:2586/docintel-alerts> |
| Object store browser | <http://localhost:19001> (keys from `.env`) |
| Qdrant dashboard | <http://localhost:6333/dashboard> (asks for `QDRANT_API_KEY` from `.env`) |

The first three are published on every interface. The rest bind to loopback, so they answer
only on the machine that runs the stack; `DATA_PLANE_BIND` in `.env` widens that. Every secret
comes from `.env`: `docker compose` refuses to start when one is missing.

### Stop and clean up

```bash
./scripts/stop.sh             # stop, keep data
./scripts/cleanup.sh          # remove containers
./scripts/cleanup.sh --data   # also delete volumes (database, vectors, objects)
./scripts/cleanup.sh --all    # also delete the pulled models
```

## Configuration

- `config/defaults.env` holds the model names and sampling defaults. `.env` (created by setup,
  never committed) overrides them and holds the generated secrets; `.env.example` documents every key.
- Default models: `qwen3.5:4b:6bit` for generation, `qwen3-embed:0.6b:8bit` for embeddings,
  `qwen3-reranker:0.6b:8bit` for reranking.
- Tenant admins and platform admins can change the generation model and sampling profile from the
  UI without a restart.
- Other runtimes: `./scripts/docintel.sh setup ollama` or `setup vllm`.

## Tests and evaluation

```bash
./scripts/test.sh all                   # unit and integration tests of every service (needs Docker, no running stack)

cd tests/integration
uv run --frozen python run_tests.py        # product harness against the running stack, through the gateway
uv run --frozen python run_tests.py --retrieval-only --compare-baseline  # retrieval per question against baseline.json
uv run --frozen python run_authz_suite.py  # who may call what, and that forged tokens are refused
uv run --frozen python run_acl_suite.py    # document access lists, as two users of one tenant
uv run --frozen python run_ingestion_suite.py  # each accepted file type, from upload to a cited answer
uv run --frozen python run_injection_suite.py  # orders planted in documents are not followed
uv run --frozen python run_failure_suite.py    # colliding requests, one dependency stopped at a time, a backend moved to a new address (stops, starts and re-attaches containers)
```

The harness seeds three public datasets (HR policies, Hugging Face documentation, CUAD commercial
contracts) into a throwaway tenant, asks 29 questions of which some must be answered and some must
be declined, checks sources, keywords and abstention, and removes the tenant's documents again.
With `--retrieval-only` it skips generation and also asks 68 questions that each name the document
(or passage) that answers them; `--compare-baseline` fails the run when a question that found its
document in [`baseline.json`](tests/integration/baseline.json) no longer does.
Questions and thresholds live in [`tests/integration/queries.yaml`](tests/integration/queries.yaml).

CI runs the build, tests, linters, OPA policy tests and script tests of every module on each pull
request.

## Known limitations

The system has been reviewed against production practice and not everything found is fixed. The
maintained list is the "open decisions" in
[MENTAL-MODEL §8](docs/dev/MENTAL-MODEL.md#8-decisions-index). The ones that matter most to
someone deciding whether to reuse this code:

- **Internal trust is signed, and the keys live in `.env`.** A user's identity reaches a backend
  in a token the gateway signs per request with a key only it holds (one backend, 60 seconds);
  a backend calling another signs with its own key, and each backend lists the services it
  accepts. What remains: a listed service may call any route of its callee that needs no user or
  platform role, for any tenant, and every private key is a line in `.env` and a container
  environment variable, not a secret-manager entry
  ([contract](docs/contracts/internal-auth.md), [ADR-0003](docs/adr/0003-gateway-signed-identity.md),
  [ADR-0004](docs/adr/0004-per-service-keys.md)).
- **A script running in the page can act as the user while the page is open.** It cannot take a
  credential away: the gateway holds the tokens and the browser an HttpOnly cookie
  ([ADR-0011](docs/adr/0011-browser-session-at-the-gateway.md)). The Content-Security-Policy and
  the answer sanitiser are what keep such a script from running.
- **Pipeline delivery is at least once, not exactly-once.** An event or stream entry can be
  delivered twice. document-service applies an event once and ignores the result of an
  ingestion from before a document was reprocessed or a finished one uploaded again, but a document queued twice is ingested twice.
  Entries a consumer cannot process end in a dead-letter stream that nothing replays
  automatically ([ADR-0006](docs/adr/0006-stream-redelivery-and-dead-letter.md),
  [ADR-0007](docs/adr/0007-event-envelope-and-attempt-identity.md)).
- **No distributed tracing.** Pipeline events carry a W3C `traceparent` and services log its
  trace id, but no service exports spans.
- **Tenant creation and deletion are not atomic** across Zitadel, PostgreSQL, Qdrant and the
  object store. A Zitadel failure answers 502 and leaves the tenant row and data as they were,
  but other failures midway need manual cleanup. A deleted tenant's id is retired and never
  reused; freeing it is a manual clean-up.
- **Deleting a tenant does not end its users' sessions.** The gateway validates tokens locally, so
  access tokens issued before the deletion keep working for up to 15 minutes while the data is
  deleted, and can write rows under the retired id; a demoted user likewise keeps the old role
  until the token expires.
- **admin-service's Zitadel account can do far more than admin-service does.** Its built-in
  instance role (`IAM_ORG_MANAGER`) can change any user's credentials and roles in every
  organisation, so a leak of its token compromises every organisation of the instance
  ([contract](docs/contracts/admin-authorisation.md#identity-provider-accounts)).
- **The compose networks are not a security boundary.** Services are grouped into networks, but
  Zitadel and Langfuse connect to PostgreSQL as its superuser, Langfuse holds the object store's
  root keys and shares a ClickHouse user with analytics, and on Docker Desktop or OrbStack any
  container reaches the loopback-published development ports through the host.
- **One Qdrant key opens every tenant's vectors.** All four services that call Qdrant, and the
  scripts, share one API key with full access; which tenant's collection a call touches is decided
  by the calling service. The key travels over plain HTTP inside the compose network.
- **Platform versions lag.** Spring Boot, Kotlin and a few libraries are a major behind
  ([versions](docs/versions.md)).
- **Evaluated on small local models.** Answer quality figures come from 4B-class models on one Mac
  and one Linux GPU box; the labelled question set is small and has known labelling errors.

## Documentation

| For | Read |
|---|---|
| Understanding and changing the system | [docs/dev/MENTAL-MODEL.md](docs/dev/MENTAL-MODEL.md) |
| Why it is built this way | [docs/adr/](docs/adr/) |
| Interfaces between services | [docs/contracts/](docs/contracts/), [docs/api/](docs/api/) |
| Pinned versions | [docs/versions.md](docs/versions.md) |

Older documents under `docs/` (`architecture.md`, `TECHNICAL.md`, `services/`, the `part2*` specs)
describe earlier designs and are kept for history; where they disagree with the mental model, the
mental model and the code are right.

## License

MIT, see [LICENSE](LICENSE).
