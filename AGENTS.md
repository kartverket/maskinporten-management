# AGENTS.md

Maskinporten Management manages Kartverket's Maskinporten scopes through
[Digdir's API](https://api.samarbeid.digdir.no/swagger-ui/index.html). The server does no authentication itself: the
platform checks the calling app before a call reaches it. When external filtering is on, the server sends the
caller's `X-Forwarded-Client-Cert` header to the filtering service, which decides which scopes the caller sees. See
[README.md](README.md) for its API and how to run it, and [.env.example](.env.example) for every setting.

| Module | What it is |
| --- | --- |
| `maskinporten-management-client` | Kotlin library for other services: calls Digdir and gets Maskinporten tokens. |
| `maskinporten-management-rest-server` | Ktor server exposing the client as a REST/JSON API. Shipped as a Docker image built with Jib. |

Kotlin 2.4, Ktor 3, kotlinx.serialization (Jackson only in the server's `ScopeJson.kt`, to read a new scope strictly),
Gradle with two version catalogs: `gradle/libs.versions.toml`, and Ktor's own `ktorLibs`, whose version is set in
`settings.gradle.kts`. Code compiles for Java 25 (Gradle toolchain, provisioned if missing), whatever JDK runs Gradle.
CI, `.java-version` and the server's image use Java 25.

## Commands

```bash
./gradlew build                     # compile, ktlint and all tests
./gradlew ktlintFormat              # fix formatting
./gradlew :maskinporten-management-rest-server:test --tests '*.ScopesTest'   # one test class
./gradlew generateOpenApiSpec       # rewrite openapi.json after an API change
scripts/dev.sh                      # run the server on :8080 with fakes for Digdir and the filtering service
```

Before you finish a change:

1. Run `./gradlew generateOpenApiSpec`. It is quick, and `openapi.json` only changes if the spec did.
2. Run `./gradlew build`. It must pass.

## Running locally

Follow README.md's [Getting started](README.md#-getting-started). `scripts/dev.sh` runs the server from its `local`
source set, with a fake Digdir in `FakeDigdir.kt` and a fake filtering service in `FakeFilteringService.kt`. When the
server starts calling Digdir in a new way, the fake must answer it as Digdir does, see Digdir's spec in
`maskinporten-management-client/maskinporten-api.json`. The audit log is always on locally, with token issuers from
mock-oauth2-server in `LocalIssuers.kt`, which tests reuse through `TestIssuers`.

## Conventions

- **Strong types.** A domain value is a `value class` with a private constructor and an `of()`. Where the value has
  rules, `of()` rejects invalid input with `require`, as in `Scope.kt` and `OrganizationNumber.kt`. `AccessToken.of`
  checks nothing. In new code, parse at the edge and don't pass raw strings on. The body of a new or changed scope is
  the exception: the client's `createScope` and `updateScope` take it as a JSON `String`, since Digdir gets it
  unchanged. The server reads a new scope strictly with `ScopeJson` first.
- **Few comments.** Comment only a reason the code cannot show, like the path traversal note in
  `OrganizationNumber.kt`. Don't restate the code, and don't add KDoc to obvious members.
- **Explicit API in the client.** The client module uses `explicitApi()`, so declarations need an explicit
  visibility. Make `public` only what other services need.
- **Our model of Digdir's answers.** The client models Digdir's API, and the server models its own API. The server
  answers with the models in `scopes/` and `scopeaccess/`. They use Digdir's field names, but hold only the fields we describe.
  The routes make them from the client's classes with `from(...)`, and they reuse the client's enums and value types.
  To answer with a field Digdir adds, add it to both classes and to `from(...)`. A 4xx from Digdir's API keeps its
  status, as the type `upstream-rejected` with Digdir's `error_description` (or else `error`) as `detail`, and
  Digdir's whole answer goes to the log. A 401 is the exception: Digdir refused our token, not the caller's request,
  so the server answers 502. Any other status from Digdir is a 502 too, and so is every `DigdirException`: Digdir
  out of reach, Maskinporten refusing a token, or an answer the client cannot read. An enum value Digdir adds later
  becomes `UNKNOWN` through `OrUnknownSerializer`. Digdir lets us see and change only the scopes of the organisation
  in our token, Kartverket (971040238), whose prefix is `kartverk`. Digdir's `prefix` field is only that part before
  the colon, while a prefix from the filtering service is the start of a whole scope, like `kartverk:matrikkel`.
  Deleting a scope in Digdir only sets `active` to `false`.
- **Errors.** The server's errors follow Problem Details (RFC 9457), as `application/problem+json`. A route reads
  its query, path parameters, headers and body through one `RequestInput`, which collects every invalid field, and
  calls `requireValid()` before calling Digdir, so a caller gets all the errors at once. `RequestInput` throws
  `InvalidRequestException` with a `FieldError` for each field that failed, or `MalformedRequestException` for a
  request that cannot be read. `errorResponses()` in `problem/ErrorHandling.kt` answers them with `respondProblem(...)`:
  `type` is a `tag:kartverket.no,2026:` name from `ProblemType` that says what went wrong, `title` comes from the
  type, and `status` from the HTTP status.
- **Logging.** The logger `access` writes one line per incoming call, unless `accessLog.enabled` is off. Every line
  logged during a call has `int_request_id` (our own, always new) from the MDC, `ext_request_id` when the caller sent
  a safe `X-Request-Id`, and `workload` (the calling app) when the last entry in
  `X-Forwarded-Client-Cert` has a SPIFFE URI. Without one, `workload` is left out. The logger `outgoing` writes a line
  before and after every outgoing call, with only the method and URL. Never log headers or request bodies, since
  they can hold our Maskinporten token. A request the caller got wrong is logged as one line at most. A stack trace
  is only for a real failure, like Digdir out of reach, Cloud KMS or the filtering service failing, or an unhandled
  exception.
- **Audit log.** The `audit/` package is opt-in (`AUDIT_LOG_ENABLED`) and must stay generic, since the project is
  open source: no Kartverket names or URLs in its code or defaults. A route that changes something wraps its call to
  Digdir in `audit.write(call, action, target, detail) { ... }`, and a read in `audit.read(...)`. It writes a `success`
  or `failure` event after the call, and an `attempted` event before it when `AUDIT_INTENT` is on. A failure to write
  an event never fails a call: a sink that fails is logged to `audit.failure`, with no event fields that could name
  the user, nor the exception's message. Name an action
  `<feature>.<past tense>`, like `scope.deleted`. Put identifiers in `detail`, and only the names of changed fields,
  never their values or the token. The user's token is checked before Digdir is called, and a refused token is a
  401 (`ActorTokenException`), while an issuer out of reach is a 502 (`TokenIssuerException`). The server accepts
  only tokens issued to itself. Read the audit ADR before widening that. A new field in an event bumps
  `audit.version` if it changes the meaning of an existing one. Events go to an `AuditSink`: `LogbackAuditSink` or
  `OtlpAuditSink`. Both write the same `AuditEvent.fields()`, so a new field reaches both.
- **Server setup.** `main()` reads the settings into `AppConfig` and `DigdirConfig` and starts the server. `Application.module(...)`
  installs the plugins and adds the routes, and gets the client and the filtering as parameters. Keep that wiring in
  `module(...)`, so that tests and production run the same code.
- **Packages.** The server's code is grouped by feature: `scopes/` and `scopeaccess/` each hold their routes
  (`Route.scopes(...)`, `Route.scopeAccess(...)`), their OpenAPI operations and their models. `problem/` holds the
  error answers, `observability/` the call logging and the outgoing call log, `audit/` the audit log, and `config/`, `filtering/` and `kms/`
  the settings, the filtering service and Cloud KMS. The root keeps `Main.kt`, `OpenApi.kt` with the parts the
  operations share, and `RequestInput.kt`. Tests sit in the package of the code they test.
- **The OpenAPI spec is generated.** Every route has `.describe(...)`, with the operations in each feature's
  `*OpenApi.kt`, except `/openapi` and `/health/live`, which use `.hide()`. Fields are described with `@JsonSchema`
  annotations on the server's models. `maskinporten-management-rest-server/openapi.json` comes from
  `generateOpenApiSpec`, and `OpenApiSpecFileTest` fails when it is stale.
- **Settings.** A new setting goes in `application.yaml` as `"$?ENV_VAR"` and is documented in `.env.example`. Read
  it once, into `AppConfig` in `config/Config.kt`, or into `DigdirConfig` there if only calling Digdir needs it, with
  the helpers there, like `required` and `seconds`: they treat an empty value as unset, and their errors name the
  `application.yaml` key, like `digdirAdmin.certChain`, and end with `(see .env.example)`. Write any other error about a setting the same way. The Logback path (`logback.configFile`)
  is the exception: `main()` sets it before `AppConfig.load(...)`, since Logback only reads it when the first logger
  is created, and ignores it after that without an error.
- **Formatting** in every module is ktlint with the rules in `.editorconfig`. Run `ktlintFormat` instead of formatting
  by hand.

## Tests

- `kotlin.test` on JUnit 5. Name a test with a sentence in backticks that states the behaviour.
- JUnit silently skips a test that returns a value. A test written `= runBlocking { ... }` returns what its last line
  returns, so declare `: Unit` or use a block body.
- No mocking library. Fake an `OutgoingHttpClient` with a lambda. `json(...)` and `recording(...)` in the client's
  `src/testFixtures` help, in the tests of both modules.
- Server tests start the app with `testServer(...)` from `TestServer.kt`, which runs `module(...)` with a fake
  Digdir. Tests of settings call `AppConfig.load(...)` and `DigdirConfig.load(...)`.
- Shared test helpers live in the client's `src/testFixtures`: `DigdirJson.kt`, `TestKeys.kt` and `FakeHttp.kt`.
- `DigdirJsonTest` checks the answers in `DigdirJson.kt` against Digdir's spec, the client's `maskinporten-api.json`,
  with `DigdirSpec`. A field the spec does not have fails the test. A new kind of Digdir answer goes in `DigdirJson.kt`
  and gets a check there.

## Decisions (ADRs)

Important decisions are recorded as Architecture Decision Records in `docs/adr`. Examples are choosing a library or
framework, changing the API contract, and security-relevant choices. Read the relevant ADRs before changing what they
cover. When a change makes a decision like this, suggest an ADR, but don't write one unless asked.

There are two templates. Pick the one that fits how much is at stake, or ask for guidance if unsure:

- **Brief** (`template-brief.md`): the decision is easy to reverse, or the best option is fairly obvious. A few
  sentences each for the context, the decision and the consequences are enough.
- **Detailed** (`template-detailed.md`): the decision is costly to reverse, affects callers or other teams, or real
  alternatives were weighed. It needs the full problem statement, the options considered with their pros and cons,
  and why the chosen option won. Ask for guidance on the list of deciders (the people or teams who took part).

Name files `YYYY-MM-DD-title.md`, using the date of the decision and a lowercase, hyphenated title. Base an ADR on
where the decision was made, like a pull request or a card, and link it under References. Never change or rewrite an
accepted ADR, other than updating its status if it is superseded. Write a new one that supersedes it, and update the
old one's status.

## Boundaries

- **Always:** keep `./gradlew build` passing. Update README.md and this file when the behaviour they describe changes,
  and keep the environment variable table in README.md in step with `.env.example`.
- **Ask first:** adding a dependency; changing the REST API's paths or fields, or the client's public API. The REST
  API has users, so agree a breaking change with the product owner before it is merged.
- **Never:** commit `.env`, keys or certificates; point a local run or a test at Digdir `TEST` or `PROD`; or edit
  `openapi.json` or anything under `build/` by hand.

## Git

Write commit subjects in the imperative, saying what changes for the user of the code, like "Name the setting when
the certificate chain is not PEM". Pull requests follow `.github/PULL_REQUEST_TEMPLATE.md`.
