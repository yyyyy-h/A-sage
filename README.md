<div align="center">
  <img src="frontend/public/a-sage-icon.png" width="88" height="88" alt="A-sage">
  <h1>A-sage</h1>
  <p><em>The Loyal Minister of a Tyrant</em></p>
  <p>
    <a href="#the-workspace">Workspace</a> &nbsp;·&nbsp;
    <a href="#quick-start">Quick start</a> &nbsp;·&nbsp;
    <a href="#deployment">Deployment</a> &nbsp;·&nbsp;
    <a href="#architecture">Architecture</a> &nbsp;·&nbsp;
    <a href="#development">Development</a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/License-Not%20specified-64748B?style=flat-square" alt="License not specified">
    <a href="https://github.com/yyyyy-h/A-sage/commits/main/"><img src="https://img.shields.io/github/last-commit/yyyyy-h/A-sage/main?style=flat-square&amp;label=Last%20Commit&amp;color=427D73" alt="Last Commit"></a>
    <a href="https://github.com/yyyyy-h/A-sage/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/yyyyy-h/A-sage/ci.yml?branch=main&amp;style=flat-square&amp;label=CI" alt="CI"></a>
  </p>
  <p>
    <img src="https://img.shields.io/badge/Java-21-B65C35?style=flat-square" alt="Java 21">
    <img src="https://img.shields.io/badge/Python-3.12-3975A5?style=flat-square&amp;logo=python&amp;logoColor=white" alt="Python 3.12">
    <img src="https://img.shields.io/badge/React-256780?style=flat-square&amp;logo=react&amp;logoColor=white" alt="React">
    <img src="https://img.shields.io/badge/PostgreSQL-365E83?style=flat-square&amp;logo=postgresql&amp;logoColor=white" alt="PostgreSQL">
    <img src="https://img.shields.io/badge/Neo4j-347969?style=flat-square&amp;logo=neo4j&amp;logoColor=white" alt="Neo4j">
    <img src="https://img.shields.io/badge/Docker-2369AD?style=flat-square&amp;logo=docker&amp;logoColor=white" alt="Docker">
  </p>
</div>

---

A-sage is a self-hosted workspace that connects personal notes, conversations, tasks, and calendar events. Its Chief of Staff uses this context to identify decisions that need attention, propose a schedule, and carry out explicit requests.

A calendar might record a study session as postponed at noon. An evening review can establish that the work was completed later, after a break. The distinction matters for the next plan. A-sage keeps the original schedule, execution feedback, and personal account of the decision separate, so the reason for a change can inform future recommendations.

## The workspace

### Planning and reflection

| View | Purpose |
| --- | --- |
| **Daily brief** | Review upcoming commitments, deadlines, and potential tasks drawn from authorized notes. Adjust priorities as circumstances change. |
| **Two-day outlook** | Compare today and tomorrow on a shared timeline. Inspect existing commitments, proposed work, and time reserved for flexibility. |
| **Evening review** | Record energy, actual duration, and changes of plan. Add context in free text and explore a decision through optional follow-up questions. |
| **Planning memory** | Inspect the evidence behind recommendations, dismiss observations, and define lasting preferences. Explicit instructions for the current conversation take precedence. |
| **Goals and tasks** | Connect longer-term goals to monthly and weekly objectives. Track tasks by status, deadline, and estimated effort. Drag unscheduled work onto the calendar. |

### Calendar and task execution

The Chief of Staff distinguishes discussion from an instruction to act. A proposed daily plan remains a draft until confirmed. An explicit request can update the calendar or task board directly.

| Operation | Scope |
| --- | --- |
| **Calendar search** | Find events by date range and title, including dates beyond the two-day outlook. |
| **Calendar import** | Add up to 50 timed events across multiple dates in one request. The importer skips exact duplicates and flags overlaps while preserving existing events. |
| **Calendar changes** | Reschedule, rename, annotate, or delete an individual event. Ambiguous matches require clarification. |
| **Task management** | Search, create, edit, complete, or delete tasks. Filter by status or due date. |
| **Undo** | Reverse the latest recorded turn or select a specific receipt in the conversation. All recorded changes for that turn are reversed together. If a subsequent edit conflicts with the reversal, A-sage leaves the records intact. |

> **Calendar behavior**
>
> Confirming a full daily plan can replace upcoming Chief of Staff entries and overwrite conflicting events. Direct imports preserve overlapping commitments.

### Notes and knowledge graph

The personal library accepts PDF, Word, Excel, PowerPoint, plain text, and common image formats. Files can be uploaded, pasted into a conversation, or selected from the library. The maximum file size is **25 MB**. The Chief of Staff reads up to **eight extracted pages per attachment**. Excel extraction preserves visible worksheet names, row numbers, and column positions.

Select a passage in a note to start a discussion. Save approved drafts to a notebook and explore connections between concepts in the knowledge graph.

The personal profile brings together preferences, interests, and recent observations from conversations and authorized notes. Profile entries can be reviewed and managed independently of planning memory.

In profile settings, you can compare up to 80 recent confirmed long-term memories for changes in habits and exceptions to earlier patterns. Run a review on demand or enable a daily check. Automatic checks skip the model when the input is unchanged. Reviews use your configured model and may incur charges. Each comparison links to the original records, which you can edit or keep together.

With V71, the same review can evaluate up to 40 long-term candidates against quoted dialogue, authorized note excerpts, calendar feedback, task transitions and reflections. A second model call checks eligible patterns for counterexamples. Both chat modes use the same evidence-backed patterns. The profile groups supporting records by experience and distinguishes inferred patterns from personal confirmation.

## Quick start

Docker and Docker Compose are required.

### 1. Configure the environment

~~~bash
git clone https://github.com/yyyyy-h/A-sage.git
cd A-sage
cp .env.docker.example .env.docker
~~~

In PowerShell, use `Copy-Item .env.docker.example .env.docker` for the last step.

Set `ACCOUNT_KEY_ENCRYPTION_KEY` in `.env.docker` to **64 random hexadecimal characters**. Generate a value with OpenSSL or an equivalent secure generator.

~~~bash
openssl rand -hex 32
~~~

Keep this key in a secure backup. A restored database needs the original key to decrypt stored model credentials.

### 2. Start the services

~~~bash
docker compose --env-file .env.docker up -d --build
docker compose --env-file .env.docker ps
~~~

### 3. Create an account

Once the backend is healthy, replace the example username and password. Passwords require at least eight characters.

~~~bash
docker compose --env-file .env.docker exec backend java -jar /app/app.jar \
  --spring.profiles.active=create-user \
  --server.port=0 \
  --create-user.username=demo \
  --create-user.password='<replace-with-a-private-password>'
~~~

In PowerShell, run the command on one line without the trailing backslashes.

### 4. Connect a model

Sign in at [localhost:8080](http://localhost:8080). Open the account menu in the lower-left corner, select **User Center**, then choose a model service. DeepSeek, OpenAI and local CLIProxyAPI are available by default. Choose **Local CPA** for `http://127.0.0.1:8317/v1` (translated to the Docker host inside containers). Enter the proxy key, test the connection, select the exact model ID, choose the reasoning effort and enable the route. Testing reads `/models` without saving or generating text. The proxy must accept Chat Completions and the selected effort value. Keys are encrypted separately per account and endpoint.

For additional trusted OpenAI-compatible endpoints, set `ACCOUNT_MODEL_ENDPOINTS` to a comma-separated list of exact base URLs without trailing slashes in the Compose environment. Only allow endpoints trusted with user content. Embeddings use their own configuration.

**Data and model access.** Conversations, planning, note drafting, memory extraction, and indexing summaries use the active account’s model credentials. These features send relevant context to the configured model provider. Notes remain available for browsing and editing without a model key.

## Deployment

The default Compose stack exposes the application on port `8080`. The Python service runs on the internal network. Sessions use an HttpOnly cookie with a fixed seven-day lifetime. Retaining the PostgreSQL `dbdata` volume preserves valid sessions across container rebuilds in the same browser.

<details>
<summary><strong>Service management and network configuration</strong></summary>

~~~bash
docker compose --env-file .env.docker ps
docker compose --env-file .env.docker logs -f backend
docker compose --env-file .env.docker logs -f agent
docker compose --env-file .env.docker down
~~~

The final command stops the stack and retains named volumes. Before exposing the application publicly, replace the template credentials, configure HTTPS, and restrict database access to the private network.

Compose initializes the teaching database roles. When running Java and Python separately, run the teaching database initialization script first and configure the same `TEACHING_SCENE_TOKEN` in both services.

</details>

<details>
<summary><strong>Optional integrations</strong></summary>

**Semantic retrieval.** Shared embeddings are disabled by default. Set `SHARED_EMBEDDING_ENABLED=true` and supply `EMBEDDING_API_KEY` to enable shared embedding requests. Note citations link back to their source.

**Profile evidence graph.** Set `PROFILE_GRAPH_PASSWORD` to a password of at least eight characters in `.env.docker`. Start the stack with the Neo4j overlay.

~~~bash
docker compose --env-file .env.docker -f docker-compose.yml -f docker-compose.graphiti.yml up -d --build
~~~

Graphiti links active profile entries to supporting evidence. Neo4j uses a dedicated persistent volume. Disabling shared embeddings pauses new evidence ingestion. Existing relationships remain readable, and notes remain searchable by keyword and date.

**Web search.** The conversation agent can consult external sources and cite them in its response. Account-based search is available on the DeepSeek route only. Set `WEB_SEARCH_ENABLED=false` to disable it. See [DeepSeek search billing](https://api-docs.deepseek.com/guides/search/#billing).

</details>

<details>
<summary><strong>Application routes</strong></summary>

| Area | Routes |
| --- | --- |
| Planning | `/chief-of-staff`, `/tasks`, `/calendar` |
| Personal workspace | `/chat`, `/notes`, `/library`, `/profile` |
| Knowledge graph | `/graph` |

Direct links to `/chat/<ID>` and `/notes/<ID>` enforce account-level access controls.

</details>

## Architecture

Conversation and Chief of Staff chat invoke one compiled LangGraph state graph and share Java streaming infrastructure. The graph schedules decisions and tools. Each invocation has isolated budgets and callbacks. AgentRuns manages durable leases and recovery for both message-based entries. At tool boundaries, LangGraph pauses until Java acknowledges the remaining budgets. PostgreSQL stores these counters alongside the run. After a restart, a fresh thread restores them and rechecks permissions against current business receipts. Full graph history stays in memory only during the invocation.

~~~mermaid
flowchart TD
    UI["React workspace"] --> API["Spring Boot · identity and access"]
    API --> D["Conversation · DialogueTurns"]
    API --> C["Chief of Staff · ChiefOfStaffChat"]
    D --> R["AgentRuns · leases and recovery"]
    C --> R
    R --> PG
    D --> DA["Python · dialogue"]
    C --> CA["Python · workspace_loop"]
    DA --> L["Shared LangGraph runtime"]
    CA --> L
    L -->|Read or submit through the active adapter| J["Java · scoped workspace tools"]
    J -->|Observation or receipt| L
    J --> PG[("PostgreSQL + pgvector")]
    C --> PG
    D --> PG
    API --> P["Profile analysis and memory"]
    P --> PG
    P -.-> G["Optional Graphiti sync"]
    G --> N[("Neo4j")]
~~~

| Boundary | Current behavior |
| --- | --- |
| Decisions | Python chooses the next step using the request, permitted context and tool results. The shared loop supports reads, submissions and final responses. Ordinary chat has no calendar or task write capability. |
| Execution trace | Expand the progress section in either conversation to inspect decision counts, tool outcomes, durations, retries and recovery. Trace entries omit raw arguments and response bodies. A paused turn can prefill a follow-up for review. |
| Tool calls | Each tool dispatch in a registered run gets a UUID. Java records its fingerprint and state in PostgreSQL. A lost submission acknowledgement triggers a receipt lookup under the run lock. Read results stay out of the ledger. |
| Workspace changes | Java checks the account, tool scope, original request, target and conflicts for each submission. A successful change, its receipt and the recovery checkpoint commit together. A turn can span multiple transactions. |
| Execution limits | [Shared limits](contracts/agent-budget.json) allow 50 model decisions, 40 reads and up to 20 authorized submissions, with 50 tool calls total and a 600-second deadline. Three transient model retries are shared across a run. Three consecutive unproductive tool outcomes stop the loop. A submission can contain a batch. |
| Recovery | After a restart, ordinary chat resumes from the saved source message and commits the reply and result together. Chief of Staff chat can automatically resume from committed steps after a process restart. A lost stream alone does not establish whether a change committed. |
| Undo | Changes share a turn ID. One undo can reverse multiple submissions. Conflicting later edits can prevent reversal. |

See the [architecture guide](docs/README.md) for the live code paths, recovery limits, historical audits and migration status.

### Context assembly

The three agents share a source-backed view of personal memory. Conversation can use provisional observations, the Chief of Staff uses confirmed profile entries alongside authorized notes and planning context, and background profile analysis compares new evidence against existing observations. Recent observations are assembled on demand with their dates and expire independently of long-term preferences. The context report records counts and source categories without duplicating private excerpts.

**Recent situation.** The profile overview combines permitted notes, user messages, schedule changes, execution feedback and review supplements from the last seven calendar days with the upcoming week. Each observation links to dated excerpts. Changes and potential tensions require evidence from at least two records. These observations remain separate from long-term memory.

Opening the profile or requesting conversation or planning context can trigger an asynchronous model call using the account’s configured provider. The service checks the current source set before reuse and after generation. Results are cached in server memory and rebuilt on demand after a restart. The profile page also supports manual refresh.

The 320,000-token window reserves 16,000 tokens for generation. Ordinary conversations compact older turns as the history grows. The prompt builder preserves current instructions and schedule constraints, then fits optional sources and recent history into the remaining space. Counts refer to text supplied to the model, not to how much influence each source had.

Further reading · [Current agent architecture](docs/10-Agent-Harness架构.md) · [Teaching subsystem](docs/09-教学Agent与持久层架构.md) (in Chinese)

## Development

| Directory | Stack and scope |
| --- | --- |
| [`frontend/`](frontend/) | React, TypeScript, and the workspace interface |
| [`backend/`](backend/) | Java 21, Spring Boot, and database migrations |
| [`agent-service/`](agent-service/) | Python 3.12, dialogue and document processing, and evaluations |
| [`contracts/`](contracts/) | Shared JSON schemas and test fixtures |

### Local frontend

Start the Compose stack, then run the development server.

~~~bash
cd frontend
npm ci
npm run dev
~~~

The development server listens on [localhost:5173](http://localhost:5173) and proxies `/api` to the backend on port `8080`.

### Verification

Run the verification scripts from the repository root.

~~~bash
bash scripts/verify.sh
bash scripts/verify-agent.sh
bash scripts/verify-frontend.sh
~~~

### Dialogue evaluation

The dialogue evaluations use synthetic cases. The quality evaluation requires a model key.

~~~bash
docker compose --env-file .env.docker exec -T agent python -m app.dialogue_eval
docker compose --env-file .env.docker run --rm --no-deps -T agent python -m app.dialogue_quality_eval
~~~

The [initial quality baseline](docs/evals/dialogue-quality-v1-baseline.json) covers five synthetic cases.
