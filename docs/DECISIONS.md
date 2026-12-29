# Decisions (cross-cutting ADRs)

Architecture Decision Records that affect several roadmap items or the whole system. A decision local to one item lives in its spec (`docs/specs/<ID>-*.md`, ADR section).

Format: Status, Date, Context, Options, Decision, Consequences. Append-only: a changed decision gets a dated revision line or a new ADR that supersedes it. `Proposed` ADRs name the item that settles them.

---

<a id="adr-001"></a>
## ADR-001: Clean-room development

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The author works on similar systems professionally. The repository is public and must not contain or derive from any employer's code, configuration, internal names or documents.

### Options
- **A)** No explicit policy; rely on care.
- **B)** Clean-room: design only from public sources, cite them in each spec, and scan every commit against a local denylist of employer terms.

### Decision
**B.** CLAUDE.md rule 1. `.clean-room-denylist` is local and gitignored, because listing internal terms in the repo would itself leak them.

### Consequences
- Specs carry a `references` list of public sources.
- 2026-11-03: the automatic scan was removed (user: "Remove the denylist"; the project is personal and the check had no terms to scan). `scripts/clean-room-scan.sh` and `.clean-room-denylist` no longer exist; the rule stands as guidance in CLAUDE.md rule 1 and in the specs' `references`.
- When the origin of an idea is unclear, the agent asks instead of writing it.

---

<a id="adr-002"></a>
## ADR-002: Kotlin + Spring Boot

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The project must show distributed-backend and applied-AI engineering in a stack used at scale in industry, and fit the author's JVM background.

### Options
- **A)** Kotlin + Spring Boot.
- **B)** Go (the usual language of high-performance gateways).
- **C)** Java 21 + Spring Boot (virtual threads, Spring AI).
- **D)** Go gateway + Python agent runtime.

### Decision
**A.** User, 2026-11-03: "Kotlin + Spring Boot (Recommended)".

### Consequences
- Coroutines and `Flow` for the async model (ADR-006); Spring ecosystem for resilience (Resilience4j), metrics (Micrometer) and tracing (OpenTelemetry).
- FND-01 pins the then-current stable Kotlin, Spring Boot and LTS JDK.
- JVM startup and memory are higher than Go; OPS-03 accounts for it in the container sizing.
- 2026-11-03 (FND-01): pinned Kotlin 2.4.21, Spring Boot 4.1.2, JDK 25 toolchain; see ADR-FND-01-001 and ADR-FND-01-003.

---

<a id="adr-003"></a>
## ADR-003: English for code and documentation

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The repository is open source and read by international reviewers.

### Options
- **A)** English. **B)** Portuguese.

### Decision
**A.** User, 2026-11-03: "Inglês (Recommended)". Conversations with the author may be in Portuguese; everything committed is English.

### Consequences
Brazilian-specific features (CPF and CNPJ detection, GRD-02) keep their proper names.

---

<a id="adr-004"></a>
## ADR-004: OpenAI-compatible API surface

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
Adoption cost decides whether teams route through a gateway. Most SDKs and tools already speak the OpenAI Chat Completions API.

### Options
- **A)** A gateway-specific API.
- **B)** OpenAI-compatible endpoints, with gateway features in `x-gateway-*` headers and optional extension fields.
- **C)** Both.

### Decision
**B.** `/v1/chat/completions`, `/v1/embeddings`, `/v1/models`. The admin API lives under `/admin/v1`, the agent API under `/agents/v1`.

### Consequences
- Adapters translate other providers (Anthropic first, GW-03) to and from the OpenAI shape, including streams and tool calls.
- Unknown request fields are tolerated and passed on where the provider supports them.
- Features with no OpenAI equivalent (cache bypass, cost, request ID) travel in headers.
- 2026-11-03: v1 providers are OpenAI and Anthropic only (user: "Keep the two"). Another provider (Gemini, Bedrock, ...) or another inbound format (Anthropic Messages API) is new scope and needs the user's go-ahead; GW-07 (local models) stays `[?]`.

---

<a id="adr-005"></a>
## ADR-005: Hexagonal architecture in Gradle modules

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The gateway composes many infrastructure pieces (providers, Redis, Postgres, a broker, OTel) around policies that must be unit-testable and fast: routing, limits, cost, cache keys, guardrail verdicts.

### Options
- **A)** One Spring Boot module, packages by layer.
- **B)** One module, packages by feature, boundaries by convention.
- **C)** Gradle modules per hexagon side (`*-core` plain Kotlin with ports; adapters; `*-app` wiring), boundaries enforced by the build and by Konsist tests.

### Decision
**C.** Module list in CLAUDE.md (target), set by FND-01.

### Consequences
- Core logic is tested without a Spring context or containers, which keeps the TDD loop fast.
- Adding a provider or a store is a new adapter, not a change to core.
- More build configuration up front; FND-01 absorbs it with a version catalog and convention plugins.

---

<a id="adr-006"></a>
## ADR-006: WebFlux with coroutines on the hot path

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The gateway holds many concurrent, long-lived streaming responses (SSE) whose latency is dominated by the provider. It must translate streams chunk by chunk and cancel upstream work when a client disconnects.

### Options
- **A)** Spring MVC with virtual threads: simple blocking code, good throughput; stream translation and cancellation propagation are less natural.
- **B)** WebFlux with Reactor types throughout.
- **C)** WebFlux with Kotlin coroutines: `suspend` and `Flow` in code, Reactor only at the framework edge.

### Decision
**C.**

### Consequences
- Blocking libraries are isolated in adapters on `Dispatchers.IO`; BlockHound in the integration tests catches violations.
- 2026-11-03: BlockHound runs in every app module's test JVMs through `llmgw.spring-app`, not only in integration tests.
- Whether persistence uses R2DBC or JDBC on `Dispatchers.IO` is decided in GW-04 (local ADR).
- 2026-11-04 (GW-04): decided as R2DBC, and cross-cutting, since every later Postgres adapter follows it: [ADR-021](#adr-021).
- Reviewers check cancellation and structured concurrency (gateway-reviewer, priority 1).

---

<a id="adr-007"></a>
## ADR-007: Living documentation and the agent harness

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The project is built with AI coding agents. Without durable docs every session re-derives decisions and repeats mistakes.

### Options
- **A)** Feature-file hub (an index plus a heavy file per feature).
- **B)** Roadmap table plus a retrieval-shaped knowledge base.
- **C)** Hybrid: roadmap with permanent IDs; a spec per non-trivial item with local ADRs and an append-only log; cross-cutting ADRs here; a knowledge base (systems contracts, patterns, bugs, gotchas, runs) that agents read before acting and write after learning.

### Decision
**C.** User, 2026-11-03: "Híbrido (Recommended)". Claude Code is the only supported agent tool (user, 2026-11-03: "Só Claude Code").

### Consequences
- `scripts/docs-check.sh` (pre-commit and CI) keeps the indexes and IDs consistent.
- Skills: `preflight`, `feature-loop`, `verify-gates`, `gateway-smoke`, `ai-eval`, `docs-update`, `diagram-update`, `skill-library`. Agents: `gateway-architect`, `gateway-reviewer`, `gateway-tester`.

---

<a id="adr-008"></a>
## ADR-008: Redis for rate limits and the exact cache

- **Status:** Accepted
- **Date:** 2026-11-03, settled 2026-12-28 by RL-01

### Context
Limits must hold across replicas with one round trip per decision; the exact cache needs TTLs and fast lookups.

### Options
- **A)** Redis: atomic Lua scripts, TTLs, cluster mode.
- **B)** Postgres: simpler stack, slower and contention-prone for per-request counters.
- **C)** In-process limits with gossip: no extra dependency, approximate across replicas.

### Decision
**A**, for both. Comparison and reasoning in [RL-01](specs/RL-01-team-rate-limits.md), ADR-RL-01-001 to -007.

- **Algorithm:** one bucket per team and limit that fills with use and drains at the limit's rate, up to 5 minutes of debt. Windows tie a refund to the window it came from and forget an overrun; a log grows with traffic; GCRA's absolute time is too coarse for tokens in a Lua double.
- **Atomicity:** one Lua script per decision, on Redis's own clock.
- **Unavailable:** limits fail open after at most 100 ms. For the cache, an outage can only be a miss; CACHE-01 details it.
- **Client:** Lettuce, in `gateway-infra`'s `.redis` only, with no Spring Data Redis.
- **Why not B:** every call of a team would update one row, and the hot path would wait on the database that auth and the ledger use.
- **Why not C:** two replicas would let a team have up to twice its limit, and VISION wants limits that are consistent across replicas.

### Consequences
- Redis holds only state that may be lost: no persistence, and a restart gives each team at most one extra burst. The gateway starts and serves without Redis.
- Every key of a team carries its ID as the hash tag, so its keys share a Cluster slot. No Cluster client is built (OPS-02).
- When CACHE-01 sets `maxmemory`, the policy must be an LRU one: `volatile-ttl` would evict the buckets first.
- 2026-12-28 (CACHE-01): Redis runs with `maxmemory` and `allkeys-lru`, never `noeviction`: a full cache would make Redis refuse the limiter's writes too. The cache has its own connection, so a large reply does not hold back a limit decision.

---

<a id="adr-009"></a>
## ADR-009: Vector store for the semantic cache

- **Status:** Proposed (settled by CACHE-02)
- **Date:** 2026-11-03

### Options
- **A)** Redis vector search (one store for both caches).
- **B)** Postgres with pgvector (one store for vectors and the rest of the data).
- **C)** An in-process HNSW index per replica.

### Decision
To be taken in CACHE-02 with the `semantic-cache` eval (CACHE-03): latency, recall at the chosen threshold, operational cost.

---

<a id="adr-010"></a>
## ADR-010: Transport of usage events

- **Status:** Accepted
- **Date:** 2026-11-03, settled 2026-12-28 by COST-02

### Options
- **A)** A Kafka-compatible broker (Redpanda in dev), consumed by an idempotent ledger writer.
- **B)** A transactional outbox in Postgres, polled by the ledger writer.
- **C)** A direct write to the ledger on the request path.

### Decision
None of the three as written. **D)** A bounded in-memory queue in each replica, and one writer that inserts batches straight into the Postgres ledger. Comparison and reasoning in [COST-02](specs/COST-02-usage-ledger.md), ADR-COST-02-001.

- **Constraint kept:** the request path only puts an event in the queue. An event is applied once even if written twice, by the key of [ADR-025](#adr-025).
- **Why not A:** a broker's advantage is to outlast a Postgres outage, and the gateway does not: auth fails closed, so about 30 s into a full outage (`llmgw.auth.cache.ttl`) there are no new calls to record. The queue holds that much. No roadmap item reads the events from anywhere but the ledger.
- **Why not B:** an outbox makes an event atomic with a business row, and a provider call has none. Its insert costs what the ledger's insert costs, in the same database.
- **Why not C:** it waits on the ledger.

### Consequences
- Events are lost when the queue overflows, when a shutdown finds Postgres down, and when the process is killed. The first two are counted and logged at ERROR; the last is silent, and during an outage it takes the whole queue.
- `UsageSink` hides the transport. Look at A again when a second system must consume the events, when the ledger moves to its own database, or when auth stops depending on Postgres.
- Nothing uses Redpanda. FND-08 removes the `redpanda` service, `SharedRedpanda` and `kafka-clients`, if the user does not want a broker in v1 for its own sake. ARCH-1 keeps `org.apache.kafka` out of core.
- 2026-11-03 (FND-02): the dev stack and `test-support` run Redpanda v26.2.6 so option A can be evaluated; if COST-02 picks B, the `redpanda` service and `SharedRedpanda` are removed. Licences accepted for local and CI use only (images unmodified, nothing redistributed): Redpanda BSL 1.1 and Redis 8 (tri-licence incl. AGPLv3), user: "Redpanda + Redis 8 (Recommended)".

---

<a id="adr-011"></a>
## ADR-011: The agent runtime is a client of the gateway

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
Agents make many model calls. They need the same limits, caching, guardrails, tracing and cost accounting as any other traffic.

### Options
- **A)** The runtime embeds gateway modules and calls providers in-process.
- **B)** The runtime calls the gateway over HTTP with its own team key, propagating trace context and run and step IDs.

### Decision
**B.**

### Consequences
- `agent-*` modules never import `gateway-*` modules (Konsist rule).
- One extra network hop per model call, accepted for the uniform controls; AGT-08 links run traces to gateway spans.

---

<a id="adr-012"></a>
## ADR-012: A CLI client that talks only HTTP

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The product is two HTTP services. A back end alone is hard to demonstrate: there is nothing to watch while an agent runs. User, 2026-11-03: "Yes, add a CLI".

### Options
- **A)** No client; demo with `curl` and Grafana.
- **B)** A CLI module that imports the core modules and calls them in-process.
- **C)** A CLI that is a pure HTTP client of the public and admin APIs, like any other client.

### Decision
**C.** Module `cli/`, command `llmgw`. Framework and packaging (JVM or native image) are decided in CLI-01.

### Consequences
- `cli` never imports `gateway-*` or `agent-*` modules (Konsist rule); whatever the CLI needs is first an API, so the CLI exercises the same contract as any client.
- Live views (streamed chat, agent steps) need streaming endpoints; CLI-02 adds the run events stream to agent-app.

---

<a id="adr-013"></a>
## ADR-013: Project name and base package

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
The working name `agent-gateway` is confusable with agentgateway (agentgateway.dev), an established open-source AI gateway under the Linux Foundation. The user wants a name "tão claro quanto agent-gateway, para quem vê já soubesse o que é".

### Options
- **A)** Keep `agent-gateway`.
- **B)** A metaphor name (`portaria`, `comporta`): distinctive, not self-describing.
- **C)** A descriptive name with no exact GitHub collision: `kotlin-llm-gateway` or `llm-control-plane` (`switchyard` was rejected: NVIDIA's NeMo Switchyard).

### Decision
**C, `kotlin-llm-gateway`** (user, 2026-11-03: "kotlin-llm-gateway (Recommended)"). Base package `io.github.pdroacordi.llmgateway` (GitHub user `pdroacordi`); CLI command `llmgw`. Module names (`gateway-core`, `agent-app`, ...) are unchanged.

### Consequences
- The local folder is still `agent-gateway`; renaming it is a manual step outside a session. The GitHub repository is created as `kotlin-llm-gateway`.

---

<a id="adr-014"></a>
## ADR-014: Modules are created when first needed; one root package per module

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
ADR-005 lists ten target modules. FND-01 builds the Gradle skeleton and the Konsist rules that keep the hexagon (ADR-005), the agent runtime (ADR-011) and the CLI (ADR-012) apart. Most target modules get no code for several items (agent modules with AGT-01, `cli` with CLI-01, `evals` with CACHE-03). An empty module still costs build configuration, a Konsist layer with no files fails `assertArchitecture` ("Layer X doesn't contain any files", Konsist docs), and an app shell would pre-empt choices that belong to later items (CLI framework in CLI-01, the shape of `mock-provider` in FND-03). Import rules keyed by package only mean something if every module owns a distinct package root.

### Options
- **A)** Create all ten modules in FND-01 with placeholder sources.
- **B)** FND-01 creates only `gateway-core` (empty: the dependency target of `gateway-app` and the subject of the core-purity rule), `gateway-app` and `architecture-tests`. Every other module is created by the first item that puts code in it. The Konsist rules are keyed by a module table that already lists every target module with its root package and role, so a new module is under the rules from its first file, and an unlisted module fails a classification test.
- **C)** B plus empty `agent-core` and `agent-app`, so the ADR-011 rule has real files to scan from day one.

### Decision
**B.** Each rule is proven to fire by a violating fixture ([`patterns/architecture-rule-with-violating-fixture`](knowledge/patterns/architecture-rule-with-violating-fixture.md)), so the ADR-011 and ADR-012 rules are live before their modules exist, which removes C's only advantage. Root packages under `io.github.pdroacordi.llmgateway` (ADR-013):

| Module | Root package | Role | Created by |
|---|---|---|---|
| `gateway-core` | `.gateway.core` | core | FND-01 |
| `gateway-providers` | `.gateway.providers` | adapter | GW-01 |
| `gateway-infra` | `.gateway.infra` | adapter | first item with infra code (FND-02 or GW-04) |
| `gateway-app` | `.gateway.app` | app | FND-01 |
| `agent-core` | `.agent.core` | core | AGT-01 |
| `agent-app` | `.agent.app` | app | AGT-01 |
| `cli` | `.cli` | client | CLI-01 |
| `mock-provider` | `.mockprovider` | app (ADR-FND-03-003) | FND-03 |
| `evals` | `.evals` | tool | CACHE-03 |
| `architecture-tests` | `.architecture` | tool | FND-01 |
| `test-support` | `.testsupport` | tool (ADR-017) | FND-02 |

### Consequences
- The item that creates a module includes it in `settings.gradle.kts`, applies exactly one convention plugin, adds it to the merged Kover report in the root build, and puts every file under the module's root package. A module missing from the table, or a role change, is a local ADR in that item's spec plus an edit of the table in `architecture-tests` and here.
- Sub-packages inside a root (by feature, e.g. `.gateway.core.routing`) are the creating item's choice.
- Spring wiring annotations are allowed only in modules with the `app` role; if FND-03 makes `mock-provider` a Spring Boot app it changes that module's role, with a local ADR.
- Details and the rule list: [`specs/FND-01-gradle-skeleton.md`](specs/FND-01-gradle-skeleton.md) (ADR-FND-01-005, ADR-FND-01-007).
- 2026-11-03 (FND-03): `mock-provider` takes role `app` (a Spring Boot WebFlux service on port 8090) with an empty `dependsOn`, so it imports none of our packages; ARCH-6 allows its wiring and ARCH-10 confines its error mapper to `.mockprovider.error`. See [ADR-FND-03-003](specs/FND-03-mock-provider.md).
- 2026-11-03 (FND-02): `test-support` added (role tool, ADR-017); `gateway-infra` is not created by FND-02 and comes with GW-04 or the first item with infra code.
- 2026-11-04 (GW-04): `gateway-infra` created, with `.gateway.infra.postgres` and `.gateway.infra.cache`.

---

<a id="adr-015"></a>
## ADR-015: Request ID and error contract

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
GW-01, GW-02, GW-04, RL-01, GRD-01, COST-02, COST-03, OBS-01 and CLI-01 all produce or consume request IDs and error responses. Each of them needs the same ID semantics and the same error shape:
- CLAUDE.md makes usage events idempotent by request ID.
- ADR-004 promises OpenAI compatibility: OpenAI returns `x-request-id`, accepts `X-Client-Request-Id`, and SDKs read `{"error":{"message","type","param","code"}}` and pick the exception class by status.
- CLAUDE.md asks for one place that maps failures to that envelope.

### Options
Full options and reasoning in [FND-04](specs/FND-04-request-context-and-errors.md), ADR-FND-04-001 to -007. In short:
- Request ID: accept the client's value; always generate; or a gateway-specific header.
- Error format: the OpenAI envelope or RFC 9457 problem details.
- Mapping: controller advice plus Boot's handler, or one `WebExceptionHandler`.

### Decision
- **Request ID:**
  - The gateway generates a UUIDv7 for every request and returns it in `x-request-id` on every response WebFlux handles, errors and 404s included.
  - A request's own `x-request-id` is ignored.
  - A client may send `x-client-request-id`: 1 to 512 printable ASCII characters, echoed back, otherwise 400.
  - The request ID is the usage-event idempotency key and is never the trace ID. OBS-01 records it on the server span as `http.response.header.x-request-id`.
- **Errors:**
  - Every error body is the OpenAI envelope, exactly four members, `application/json`, never problem+json.
  - Expected failures are variants of the sealed `GatewayError` in `gateway-core`. One table there gives each variant its status, `type` (mirroring OpenAI's value for the same condition) and `code` (the stable discriminator).
  - A shipped (status, type, code) row never changes; a new condition gets a new code.
  - Messages never carry request content or exception messages; 5xx messages end with the request ID.
  - The reserved rows for 401, 403, 404 model, 429, 429 quota, guardrail 400, 502, 503 and 504 are in FND-04 section 4.
- **One mapper per app module:**
  - It lives only in `<app root>.error` (Konsist ARCH-10): a `WebExceptionHandler` that replaces Spring Boot's default, with no `@ControllerAdvice` anywhere.
  - Handlers and filters raise `GatewayErrorException(GatewayError)`.
  - After the response is committed (streams), the error becomes an SSE error event carrying the same envelope (GW-02).

### Consequences
- Each later item adds its variant and table row and inherits the request ID, the envelope and `x-request-id` on its errors without further work.
- AGT-01 decides whether `/agents/v1` uses the same envelope. The default is yes, so the CLI parses one shape. agent-app cannot import `gateway-core` (ADR-011), so it keeps its own small table; ARCH-10 already confines its mapper to `.agent.app.error`.
- COST-02 can store the request ID as a Postgres `uuid` with time-ordered inserts.
- 2026-11-04 (GW-04): request content in a message includes the path, so the `unknown_url` message is `Unknown request URL.`. The stability rule covers (status, type, code), which did not change; a message is for humans (ADR-GW-04-020).

---

<a id="adr-016"></a>
## ADR-016: Tests that need Docker run in their own suite

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
From FND-03 on, some tests need a Docker daemon: the mock-provider image test (ADR-FND-03-002), then the Testcontainers base classes of FND-02 (Postgres, Redis, the broker) and every adapter's integration tests. Mixing them into `test` makes the fast TDD loop depend on Docker and slows it down.

### Options
- **A)** Everything in `test`; Docker always required.
- **B)** Docker tests skipped when Docker is absent (`disabledWithoutDocker`): a missing daemon turns into a silent pass.
- **C)** A separate `integrationTest` suite per module for tests that need Docker, wired into `check` (so `./gradlew build` and CI run it); `./gradlew test` stays Docker-free.

### Decision
**C.** Without a daemon `integrationTest` fails with Testcontainers' own message, never skips. Spring-context tests that need no container (WebTestClient against the app, FND-04) stay in `test`.

### Consequences
- FND-03 creates the suite (a convention plugin or Gradle JVM test suites, its local choice) and the first Docker test; FND-02 adds the Testcontainers base classes to it.
- CLAUDE.md Testing and `verify-gates` list `./gradlew integrationTest`; `./gradlew build` needs Docker running.
- Kover measures both suites.
- 2026-11-03 (FND-02): the fixtures are lazily started singleton objects in `test-support`, not base classes (a test may need several services); ARCH-11 enforces Docker-only-in-integrationTest (ADR-017).

---

<a id="adr-017"></a>
## ADR-017: Test fixtures live in a test-support module, used only by integrationTest sources

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
ADR-016 promised Testcontainers fixtures for every module's `integrationTest` suite. Their consumers span families: gateway-infra, gateway-app, gateway-providers, agent-app and cli. ARCH-4 forbids `agent-*` from importing `.gateway`, and ARCH-9 checks every source set against `dependsOn`.

### Options
- **A)** `java-test-fixtures` in gateway-infra: agent-app cannot use it (ARCH-4), and gateway-infra would exist only for fixtures.
- **B)** Fixtures copied per module.
- **C)** A module `test-support` (role tool, root `.testsupport`, imports nothing of ours), plus a `testDependsOn` column in the module table that ARCH-9 honours only in `integrationTest` source sets, plus a new rule ARCH-11.
- **D)** Spring `@TestConfiguration` containers only: plain adapter tests are left out.

### Decision
**C.** ARCH-11: `org.testcontainers` is referenced only from `integrationTest` source sets and from test-support's main; `.testsupport` is referenced only from `integrationTest` source sets of modules whose `testDependsOn` lists test-support (gateway-providers, gateway-infra, gateway-app, agent-app, cli). Core modules, mock-provider, evals and architecture-tests have none. test-support has no production code and is not in the merged Kover report. Details: [FND-02](specs/FND-02-local-stack.md), ADR-FND-02-006 to -008.

### Consequences
- A module that needs containers adds `integrationTestImplementation(project(":test-support"))`.
- ADR-016's "Docker only in `src/integrationTest`" becomes a checked rule.
- Image versions shared with `deploy/compose.yaml` are kept equal by `StackContractTest`.
- 2026-11-03 (FND-02 review): ARCH-11 also forbids `org.testcontainers` in core modules' `integrationTest` sources (every core source set; core tests are plain JUnit). Because Konsist reads no `.kts`, the build adds `checkTestSupportClasspath` (in `llmgw.kotlin-jvm`, part of `check`): it fails when `:test-support` or `org.testcontainers` resolves on a `main` or `test` classpath of any module but test-support.

---

<a id="adr-018"></a>
## ADR-018: Chat domain model and JSON handling

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
GW-02, GW-03, GW-05, GW-06, RL-02, CACHE-01, GRD-02 and COST-02 all work on the same request and response. ADR-004 promises that unknown fields pass through; CLAUDE.md keeps core plain Kotlin and provider types behind the port; FND-04 left the JSON library to GW-01. The OpenAI request has 37 members and grows, while the gateway reads few of them.

### Options
Full options and reasoning in [GW-01](specs/GW-01-chat-completions.md), ADR-GW-01-001 and -002. In short:
- Model: every member typed in core; an opaque body; typed members for what the gateway reads plus neutral extras.
- JSON: Jackson 3 data binding with its Kotlin module; kotlinx.serialization; Jackson 3 tree model at the edges.

### Decision
- **Model:**
  - A domain type has typed fields only for what the gateway itself reads, and `extras: JsonValue.Object` for the rest, at each level (request, message, content part, completion, choice, assistant message, usage).
  - `JsonValue` is a sealed type in `gateway-core`; numbers keep their JSON text. Extras are the gateway API's members, which ADR-004 makes the OpenAI shape; they are not an adapter's wire type.
  - A member moves from `extras` to a typed field when an item must read it.
  - Core types that carry prompt or completion text override `toString`.
- **JSON:**
  - Jackson 3, through Boot's `JsonMapper`, tree model only, at the HTTP edge and in adapters. No `jackson-module-kotlin`, no kotlinx.serialization.
  - `gateway-core` knows neither library (ARCH-1, `checkCoreClasspath`).
  - The conversion `JsonNode` to and from `JsonValue` lives in `.gateway.providers.json`.

### Consequences
- A new OpenAI member passes through with no code change.
- An adapter for a provider that cannot take a member declares what it does with it (GW-03).
- CACHE-01's key covers `extras`. GRD-02 states what it does with text inside `extras`.
- The error envelope and its codec path are unchanged.
- Readers and writers are explicit code, unit-tested without Spring; no reflection runs on the hot path.

### Revision (2026-11-04)
"A member moves from `extras` to a typed field when an item must read it" now means: when `gateway-core` or the app must read it. An adapter that translates a member reads it from `extras`, which this ADR already defines as the gateway API's members in the OpenAI shape. This replaces GW-01's expectation that GW-03 promotes the sampling members. Reason: promotion would give each member three states (typed, `null`, wrong type left in `extras`) and rewrite `OpenAiRequestWriter` for members no core policy reads. RL-02 reading `max_tokens` would be the first promotion. Options and reasoning in [GW-03](specs/GW-03-anthropic-adapter.md), ADR-GW-03-017.

### Revision (2026-11-04)
"Tree model only" has one exception: a large value the gateway only carries. An embeddings reply is read with Jackson's streaming API inside `gateway-providers`, and each vector is held as raw bytes (`RawJson` in core), neither a tree nor a `JsonValue`. Requests and every other reply stay on the tree. Reason: 6.3 million floats in one valid reply are over 1 GiB as trees, by estimate, and a tree rewrites literals. Core still knows no JSON library. Options and reasoning in [GW-05](specs/GW-05-embeddings.md), ADR-GW-05-005.

### Revision (2026-11-05)
Core may measure a member in `extras` without promoting it, if it never branches on the value. `UsageEstimator` and `StreamTally` count the characters of `tool_calls` there. Reason: promotion would put tool types in core and rework both adapters' readers and writers for a count used only when a provider omits usage. A member core or the app acts on is still promoted. Options and reasoning in [GW-06](specs/GW-06-tools-and-response-format.md), ADR-GW-06-003.

### Revision (2026-12-28)
Core may also ask whether a member in `extras` is present and not `null`, without reading its value. The response cache does so for a reply's `refusal`, and by name alone for `web_search_options`. Reason: promoting `refusal` would give every reply on both adapters a field with three states, for one yes-or-no question. A member whose value core acts on is still promoted. Reasoning in [CACHE-01](specs/CACHE-01-exact-response-cache.md), section 5.

---

<a id="adr-019"></a>
## ADR-019: Streaming contract

- **Status:** Accepted
- **Date:** 2026-11-03

### Context
GW-03, RTE-02, RL-02, COST-02, GRD-05, CACHE-04, OBS-01 and CLI-01 all work on the same stream. ADR-015 says an error after commit becomes an SSE event with the same envelope; CLAUDE.md allows fallback only before the first byte and wants usage from the provider. Each of those items needs one answer to: what the port returns, when the status is fixed, how a failed stream ends, and how the gateway learns usage.

### Options
Full options and reasoning in [GW-02](specs/GW-02-sse-streaming.md), ADR-GW-02-001, -002, -005 and -007. In short:
- Port: `Flow<ChatChunk>` with exceptions; a suspending open returning a flow; a cold flow of sealed events.
- Chunks: forward bytes after a light read; translate to typed core with extras; both.
- Failure after commit: end with `[DONE]`; abort the connection; a clean end with no `[DONE]`.
- Usage: forward the client's choice; always request it.

### Decision
- **Port:** `ChatModelPort.stream` returns a cold `Flow<ProviderStreamEvent>`: chunks, then exactly one terminal event. An expected failure is a value at any position. Cancelling the collector cancels the provider call.
- **Commit point:** the first frame, after a 2xx and the first valid chunk, marked by `ChatStreamEvent.Started`. Before it, a failure is an ordinary error response through the one mapper; fallback and headers may change only before it.
- **Chunks:** every chunk is translated to `ChatChunk`, typed plus `extras` (ADR-018). A typed field holds only a value of the expected type, so presence and `null` survive.
- **Failure after commit:** one `data` event with the ADR-015 envelope, no `[DONE]`, and a clean end of the body. `[DONE]` means success and nothing else.
- **Usage:** the gateway always requests it upstream and shows it only to a client that asked. When the provider omits it, the estimate is flagged by `"x_gateway":{"usage_estimated":true}` on the usage chunk, since no header can follow commit.
  - 2026-11-04: the member is named `llmgw`, not `x_gateway` (user: "llmgw (Recommended)"), matching the CLI and unlikely to collide with a future OpenAI field.
- **End of stream:** `StreamSummary` is reported exactly once, for every outcome, with a `Usage` always present. A terminal event beats a late cancellation.

### Consequences
- An adapter emits the same events, whatever its provider's wire format.
- RTE-02 falls back inside the cold flow, before `Started`.
- RL-02 and COST-02 consume `StreamSummary`, including for cancelled streams.
- GRD-05 and CACHE-04 work on `Flow<ChatStreamEvent>`.
- An access log shows 200 for a stream that failed after commit; OBS-02 counts failures from `StreamSummary`.
- What OpenAI itself sends after an in-band error has no public document; a `live` call can check it.

---

<a id="adr-020"></a>
## ADR-020: Translation contract for an adapter whose provider has a different shape

- **Status:** Accepted
- **Date:** 2026-11-04

### Context
GW-03 is the first adapter that cannot forward `extras`. RTE-02, RL-02, COST-01, COST-02, AGT-02 and GW-06 all depend on what such an adapter does with a member it cannot honour, what `inputTokens` means, when a translated stream commits, and how provider state with no OpenAI equivalent survives a client round trip. ADR-018 says only that the adapter declares what it does.

### Options
Full options and reasoning in [GW-03](specs/GW-03-anthropic-adapter.md), ADR-GW-03-005, -007, -008 and -011. In short:
- A member that cannot be honoured: drop it silently; forward it and relay the refusal; 400 from the gateway.
- Failure type: reuse `RejectedByProvider`; a new variant.
- Usage: report the provider's input count; normalise to OpenAI's meaning.
- Stream start: mirror OpenAI's role chunk at once; hold the first chunk until real output.
- Provider state with no OpenAI member: drop it; keep it server-side; return it in an extension member the client echoes.

### Decision
- **Members:** every member of the OpenAI request has an explicit rule in the adapter, held as data: translate, forward, ignore, or reject. A member that would change the output and cannot be honoured is a 400 with no upstream call; a value equal to OpenAI's documented default counts as absent; an unknown member is rejected.
- **Failure:** `ProviderFailure.UnsupportedByProvider(code, param)`, a 400 `invalid_request_error`. Nothing was sent, so RTE-02 may try another deployment.
- **Usage:** `inputTokens` is every input token the provider processed, cached and cache-write included, and `cachedInputTokens` a subset, read at the discounted rate. Provider detail objects go in `Usage.extras` in the OpenAI shape.
- **Stream:** a translated stream emits no chunk until it has output to show, so an error before that is a real status and the fallback window stays open.
- **Extension:** provider state a client must carry between requests travels in the `llmgw` member of a message, the name of [ADR-019](#adr-019). No adapter forwards `llmgw` to a provider, except by translating what it holds for its own provider.

### Consequences
- ADR-004's "passed on where the provider supports them" means, on such an adapter, "has a rule".
- The new variant adds one row to `toReply`, and a new OpenAI member is a 400 on the Anthropic path until it has a rule.
- COST-01 prices from one meaning of `inputTokens`, and needs the extension count for cache writes.
- AGT-02 echoes assistant messages whole; a client that rebuilds them from typed fields loses `llmgw`.
- `llmgw` never reaches OpenAI: `OpenAiRequestWriter` drops it at the top level of the request and from each message. On the Anthropic path a message's `llmgw` is translated, and a top-level `llmgw` has no rule, so it is a 400 `unsupported_parameter` with no upstream call.
- 2026-12-28 (COST-01): cache writes are typed in `Usage.billing`, with their lifetime split; the `cache_creation_input_tokens` extra stays for clients (ADR-COST-01-004).

<a id="adr-021"></a>
## ADR-021: Persistence: R2DBC with `DatabaseClient`, Flyway over JDBC

- **Status:** Accepted
- **Date:** 2026-11-04

### Context
ADR-006 left R2DBC or JDBC to GW-04. RTE-01, COST-01, COST-02, AGT-01 and later items store data in Postgres too, so one answer serves all of them. CLAUDE.md allows blocking only on `Dispatchers.IO` inside an adapter, and BlockHound guards the hot path.

### Options
Full options and reasoning in [GW-04](specs/GW-04-teams-and-api-keys.md), ADR-GW-04-001. In short:
- Driver: R2DBC; JDBC on a limited `Dispatchers.IO`.
- Access: plain `DatabaseClient`; Spring Data R2DBC; jOOQ.
- Migrations: Flyway over JDBC, since Flyway has no R2DBC mode.

### Decision
- **Access:** Postgres adapters live in `gateway-infra` and use plain `DatabaseClient` with explicit SQL. No Spring Data, no jOOQ.
- **Migrations:** Flyway over JDBC, at startup only, from `gateway-infra` resources under `db/migration/gateway`. JDBC never runs after startup.
- **Writes:** one statement each where possible (`ON CONFLICT`, `RETURNING`), so a race is settled by the database.
- **Fallback:** if GW-04's spike fails, JDBC behind the same port on `Dispatchers.IO.limitedParallelism(poolSize)`, recorded as a dated revision here.

### Consequences
- `gateway-infra` is created by GW-04 (ADR-014).
- `gateway-app` needs Postgres to start, in the `local` profile too; `./gradlew test` does not, because tests replace the port.
- Two URLs come from the same `LLMGW_POSTGRES_*` variables.
- An item with a real multi-statement need decides its transactions then; GW-04 has none.
- 2026-11-04 (GW-04): the spike passed on Linux with one named BlockHound allowance, the SCRAM nonce, so the fallback was not used ([GW-04](specs/GW-04-teams-and-api-keys.md) Log, S1 to S6).

---

<a id="adr-022"></a>
## ADR-022: Caller identity at the edge

- **Status:** Accepted
- **Date:** 2026-11-04

### Context
RL-01, CACHE-01, GRD-01, COST-02, RTE-01, AGT-01 and CLI-03 all depend on who is calling. CLAUDE.md says every request resolves to exactly one team before any other stage.

### Options
Full options and reasoning in [GW-04](specs/GW-04-teams-and-api-keys.md), ADR-GW-04-003, -005, -007 and -009. In short:
- Auth: Spring Security; a filter per route; one `WebFilter`.
- Team on the request: a nullable field on `RequestContext`; a separate non-null coroutine element.
- Store down: fail open; 401; 503.

### Decision
- **Filter:** one `AuthWebFilter` at `HIGHEST_PRECEDENCE + 1`, scoped by `PathPattern`, the router's own matcher, to `/v1/**` (team key) and `/admin/**` (the operator's admin key). The two credentials never cross. No Spring Security.
- **Team:** `TeamId` in core. `TeamContext`, a non-null coroutine element, exists only on an authenticated `/v1` request, and handlers read it. Core takes `TeamId` as a parameter and `ChatCall` carries it. MDC holds `teamId`.
- **Failure:** the auth store fails closed. Unexpired cached keys keep serving; any other key gets 503 `team_store_unavailable`, never 401.
- **Keys:** only an HMAC digest is stored, and the plain key is shown once.

### Consequences
- A later stage takes the team from `ChatCall`, not from a header or the context.
- A new route outside `/v1` or `/admin` fails `AuthScopeTest` until it is classified.
- `/agents/v1` belongs to agent-app, which AGT-01 secures on its own side; agent traffic reaches the gateway with a team key (ADR-011).
- Revocation reaches other replicas within the key cache TTL, 30 s by default.

---

<a id="adr-023"></a>
## ADR-023: Tracing contract and trust boundary

- **Status:** Accepted
- **Date:** 2026-12-28

### Context
RL-01, CACHE-01, GRD-01, COST-02, RTE-02, OBS-02, OBS-03 and AGT-08 add stages to, or read, the same trace. Each needs one answer to: how a stage gets its span, whose trace it is, and what may be on it. Callers are teams with a key, not trusted infrastructure. W3C Trace Context lets a front gateway restart a trace, and warns that a caller's flags can force tracing. ADR-011 makes the agent runtime a caller that sends trace context.

### Options
Full options and reasoning in [OBS-01](specs/OBS-01-tracing.md), ADR-OBS-01-001 to -007. For the boundary:
- **A)** Continue the caller's trace, sampled flag included (Boot's default). One tree with the caller, but any client chooses our trace IDs and overrides our sampling, up or down.
- **B)** Continue it only for chosen teams. A setting per team that nothing needs before AGT-08.
- **C)** Always start a new trace, with a span link to the caller's span.

For the provider side: send `traceparent`, or send nothing.

### Decision
- **Boundary:** C. Only `traceparent` is read, and only as a link; `tracestate`, baggage and B3 are ignored. Sampling is the gateway's own.
- **Providers:** no trace header is sent. It would give a third party our identifiers for no known benefit to us. `X-Client-Request-Id` already correlates a call.
- **Stages:** a stage that does I/O or takes a policy decision has one span, a child of the request's server span, opened through `RequestTrace`, which is passed as a parameter. Core uses no telemetry library (ARCH-1).
- **Content:** a span holds typed facts from core. Attribute names exist only in `gateway-infra`'s `.otel`. No path, query, exception, provider message, client free text or prompt content is recorded; opt-in content is OBS-03's.
- **Failure:** tracing fails open and never logs at ERROR.

### Consequences
- A new stage adds a `Stage` variant and its mapping branch; the build fails without the branch.
- An agent run and its gateway calls are separate traces joined by links. A link points from the gateway to the run, so going the other way needs the run ID on the gateway's span or a search. If AGT-08 needs one tree, it revises this ADR with a way to trust that caller, for example a property of its team key.
- The trace ID is in the log beside the request ID, which stays the ID a client quotes (ADR-015).

---

<a id="adr-024"></a>
## ADR-024: Money and pricing contract

- **Status:** Accepted
- **Date:** 2026-12-28

### Context
COST-02, COST-03, RTE-03, RTE-04, AGT-08 and CLI-03 all read prices or costs. Each needs one answer to: the unit of money, what a call without a price costs, which price applies, and what usage must say for a price to be right. Any model name passes through the gateway, so a missing price is ordinary.

### Options
Full options and reasoning in [COST-01](specs/COST-01-price-catalog.md), ADR-COST-01-001 to -008. In short:
- Unit: nano-USD; `BigDecimal`; pico-USD in a `Long`.
- No price: cost 0; a nullable cost; a sealed result with a reason.
- Key: a pattern or a name without its date; exact provider and model; the same plus the tier and input size that change the rate.
- Request time: a clock read at the end of the call; a new field; the instant in the request ID.

### Decision
- **Unit:** integer pico-USD, for rates per token and for costs. Rates equal micro-USD per million tokens. Over HTTP a rate is a decimal string in USD per million tokens, never a JSON number. Nothing rounds before display.
- **Unpriced:** a call the catalog cannot price correctly is `CallCost.Unpriced(reason)`, never 0. Pricing returns a value for every usage and never fails an answer.
- **Which price:** the row in effect at request time for the exact provider and model of the `Deployment`, the tier the provider reports it served, and the call's input size. Request time is `RequestId.receivedAt`.
- **Catalog:** append-only rows with a start; a correction is a new row, and no start lies in the past. No vendor price ships in the repository.
- **Usage:** `Usage.billing` holds what a price depends on beyond the three counts. An adapter that cannot tell reports "unknown", not a guess.

### Consequences
- A sum of costs must state how many calls it leaves out, and COST-03 decides how a budget treats them.
- A new adapter fills in `Usage.billing`, or its cache writes and tiers are charged as plain standard input.
- Sums over calls are computed in Postgres `numeric`: a `Long` holds 9.2 million USD in pico-USD.
- The ledger can point at one price row, whose rates never change.
- Pricing reads an in-memory snapshot, so it works where nothing may suspend, and another replica can use an old price for up to `llmgw.prices.refresh-interval` after an unscheduled change.

---

<a id="adr-025"></a>
## ADR-025: Usage ledger contract

- **Status:** Accepted
- **Date:** 2026-12-28

### Context
RTE-02, GRD-04, CACHE-01, CACHE-02, COST-03, COST-04 and AGT-08 write to the usage ledger or read it. Each needs one answer to: what a row stands for, what identifies it, and what it says when a cost or a token count is not known. One request can lead to several billed provider calls.

### Options
Full options and reasoning in [COST-02](specs/COST-02-usage-ledger.md), ADR-COST-02-002 to -005. In short:
- Row: one per request; one per provider call.
- Key: the request ID; a fresh event ID; the request ID and the call's index in the request.
- A call that may be billed and has no usage: no row; a price on an estimated input; a row with no tokens.
- Who records: the HTTP handlers; a decorator of the ports; the core services.

### Decision
- **Row:** one per provider call that was billed or may have been. A call that was refused or never sent has none.
- **Key:** (`request_id`, `call_index`), the index counted from 0 by the code that makes the calls. A second event with the same key changes nothing.
- **Append-only:** no row is updated or deleted. A correction is COST-03's to define, as a new row.
- **Cost:** pico-USD with the ID of the price row, or a null cost with a reason, never both and never neither ([ADR-024](#adr-024)).
- **Unknown usage:** null tokens and the reason `usage_unknown`. An estimate is used only for a call that delivered output, and is flagged.
- **Recording:** core's `CallMeter`, once per provider call, through `UsageSink`, which neither suspends, blocks nor throws. The ledger fails open: it never delays or fails a client's call.
- **Client:** the cost of a call is a decimal string in USD, in `x-gateway-cost-usd` or in `llmgw.cost_usd` beside a stream's `usage`. Absent means unknown, never free.

### Consequences
- An item that adds a provider call to a request (a retry, a repair, an embedding for a lookup) numbers it and meters it.
- A new `ProviderFailure` does not compile until it says whether the provider may have billed.
- A sum over the ledger states how many rows have no cost.
- The primary key is in time order, because the request ID is a UUIDv7: a period is a range of it, and the table can be partitioned by it.
- The ledger can be below the provider's invoice: `usage_unknown` rows, estimates and lost events. It is an account of usage, not an invoice.

---

<a id="adr-026"></a>
## ADR-026: Rate limiting contract

- **Status:** Accepted
- **Date:** 2026-12-28

### Context
RL-02, RL-03, RTE-01, RTE-02, CACHE-01, COST-03, AGT-02 and CLI-03 all meet the team's limits. Each needs one answer to: what counts, when it is counted, what a refusal looks like, and what happens when the limiter does not answer.

### Options
Full options and reasoning in [RL-01](specs/RL-01-team-rate-limits.md), ADR-RL-01-002, -004, -005 and -006. In short:
- When tokens count: before the call by estimate; after it by usage; reserved and settled.
- Where: in the services; in the handlers; in a filter before the body.
- Limiter down: refuse; limit inside each replica; let through.
- Limits: in the key cache; in Redis; in configuration; on the team's row with a snapshot.

### Decision
- **Who:** a limit belongs to a team, never to a key. All keys of a team share it.
- **Requests:** every authenticated `/v1` request counts once, at admission, before the body is read, whatever its result. A refusal does not count.
- **Tokens:** `totalTokens` of each provider call that has tokens in the ledger ([ADR-025](#adr-025)), cached input included, charged once after the call from `CallMeter`'s event. A charge is never retried and never delays a reply. RL-02 puts a reservation in front of it.
- **Refusal:** 429, `code` `rate_limit_exceeded`, `type` `requests` or `tokens`, with `retry-after`. The provider's 429 keeps `upstream_rate_limited`.
- **Headers:** OpenAI's `x-ratelimit-*` on every `/v1` reply of a team that has the limit. Absent means not known.
- **Outage:** the limiter fails open.
- **Limits:** columns on `teams`, null for the configured default, which is off. They reach the hot path as a snapshot, so a change takes up to `llmgw.team-settings.refresh-interval` on another replica.

### Consequences
- Until RL-02, a token limit can be overshot by the tokens of every call in flight. The request limit is exact, so the two are set together.
- RTE-02: a retry or fallback counts no second request, and its tokens count if it was billed.
- CACHE-01: a hit counts one request and no tokens, with no code for it.
- RTE-01: `GET /v1/models` counts as a request unless RTE-01 excludes it.
- COST-03: budgets are not limits. They need their own store and their own answer to an outage.
- An agent's calls spend its team's limits (ADR-011), so AGT-02 honours `retry-after`.

---

<a id="adr-027"></a>
## ADR-027: Response cache contract

- **Status:** Accepted
- **Date:** 2026-12-28

### Context
CACHE-02, CACHE-04, GRD-01, GRD-02, RTE-01, RTE-02, COST-03, OBS-02 and OPS-02 all meet the response cache. Each needs one answer to: whose replies are stored, what makes two requests equal, what may be stored, what a hit is to the client and the ledger, and what an outage does.

### Options
Full options and reasoning in [CACHE-01](specs/CACHE-01-exact-response-cache.md), ADR-CACHE-01-001 to -008. In short:
- Consent: on for everyone; per request; per team.
- Key: a list of members that count; the raw body; fully canonical JSON; the parsed request less a short list.
- Hit: rewritten `id` and `usage`; the stored reply unchanged.
- Client control: headers of our own; standard `Cache-Control`.

### Decision
- **Consent:** off until an operator gives the team a lifetime, at most 24 hours. A request can shorten or refuse it, never extend it.
- **Key:** two requests share a key only if the gateway would send the provider the same request. It is an HMAC over the team, the resolved provider and model, and every member but `metadata`, `user`, `safety_identifier`, `prompt_cache_key` and the stream members. An unknown member is always covered. Member order is ignored only on the request, a message and a text part.
- **Position:** after auth, the request limit, input guardrails and model resolution; before the provider. The key is therefore computed after redaction.
- **Stored:** only a complete answer with reported usage, from the provider and model in the key. Never an error, or a cut, filtered, refused or empty reply. The prompt is never stored.
- **Hit:** the stored body unchanged, with `x-gateway-cache: hit`, `age` and a cost of `0`. It counts one request and no tokens ([ADR-026](#adr-026)), and has no ledger row ([ADR-025](#adr-025)) and no `chat` span.
- **Client:** `no-cache`, `no-store` and `max-age` in their HTTP meaning, and `x-gateway-cache-ttl`.
- **Outage:** always a miss, after at most `llmgw.cache.lookup-timeout`. A write never delays a reply and is never retried.

### Consequences
- A new typed field on a request type fails a test until the key covers it or says why not. A change to the encoding, the stored format or what an adapter sends for the same call raises the version in the key's name.
- GRD-01 must run its output rules on a hit, or put the policy's version in the key.
- RTE-02 need not avoid storing fallback replies: a reply from another model than the key's is refused.
- CACHE-04 reads and writes the same entries: `stream` is not in the key.
- CACHE-02 stores something derived from a prompt, so it needs its own opt-in.
- What a hit saved is not recorded. The entry keeps the usage to price it, if COST-03 wants it.

---

<!--
Template for a new ADR (copy above this comment):

<a id="adr-NNN"></a>
## ADR-NNN: <title>

- **Status:** Proposed | Accepted | Superseded by ADR-MMM
- **Date:** YYYY-MM-DD

### Context
### Options
### Decision
### Consequences
-->
