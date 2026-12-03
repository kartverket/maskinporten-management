<div align="center">

# 🔐 Fleks · Maskinporten Management

**Kotlin library and REST service for managing Maskinporten scopes, and which organisations have access to them,
through Digdir's API.**

<br/>

[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Gradle](https://img.shields.io/badge/Gradle-02303A?style=flat-square&logo=gradle&logoColor=white)](https://gradle.org)
[![Ktor](https://img.shields.io/badge/Ktor-087CFA?style=flat-square&logo=ktor&logoColor=white)](https://ktor.io)
[![Maskinporten](https://img.shields.io/badge/Maskinporten-0069B4?style=flat-square)](https://docs.digdir.no/docs/Maskinporten/)
[![Status](https://img.shields.io/badge/status-in%20development-orange?style=flat-square)](#-about-the-project)

</div>

---

## 📖 Contents

- [🎯 About the project](#-about-the-project)
- [🧩 Modules](#-modules)
- [📦 Prerequisites](#-prerequisites)
- [🚀 Getting started](#-getting-started)
- [🔌 API](#-api)
- [📚 Using the client](#-using-the-client)
  - [Building the client](#building-the-client)
  - [Calling Digdir](#calling-digdir)
  - [HTTP client](#http-client)
  - [Environments](#environments)
- [🔑 Environment variables](#-environment-variables)
- [📝 Logging](#-logging)
  - [Audit log](#audit-log)
- [🧪 Testing](#-testing)
- [🔗 Useful links](#-useful-links)

---

## 🎯 About the project

An organisation that offers APIs through Maskinporten manages its scopes in
[Digdir's API](https://api.samarbeid.digdir.no/swagger-ui/index.html): it lists its scopes, and gives and removes
other organisations' access to them. Calling that API takes a Maskinporten client with Digdir's admin scopes, and a
business certificate to sign with.

The REST server holds both, so other apps can manage scopes over plain JSON instead. A call only reaches it after the
platform has checked that the calling app may make it. When filtering is on, lists only show the scopes the calling
app has access to.

> [!NOTE]
> The server answers with its own model of Digdir's data. A field Digdir adds is left out until this project models
> it, and a value Digdir adds to one of its lists of values becomes `UNKNOWN`. When Digdir rejects a request, the
> server answers with Digdir's status and explanation, in its own error format.

---

## 🧩 Modules

| Module                                                                       | What it is                                                                  | Published as                                                                  |
| :--------------------------------------------------------------------------- | :-------------------------------------------------------------------------- | :---------------------------------------------------------------------------- |
| [`maskinporten-management-client`](maskinporten-management-client)           | Kotlin library that talks to Maskinporten and Digdir's API directly         | nothing yet, as only the server uses it                                       |
| [`maskinporten-management-rest-server`](maskinporten-management-rest-server) | Ktor server exposing a REST/JSON API over the client                        | a Docker image, built with [Jib](https://github.com/GoogleContainerTools/jib) |

`maskinporten-management-rest-server` is the intended consumer of `maskinporten-management-client`, so other systems
can manage scopes over plain JSON without speaking Maskinporten and Digdir's API themselves.

---

## 📦 Prerequisites

- JDK 25, or let the Gradle toolchain resolver provision one
- To call Digdir: a Maskinporten client with `idporten:scopes.read` and `idporten:scopes.write`, which Digdir adds by
  hand (servicedesk@digdir.no), and the business certificate, with its private key in Cloud KMS

---

## 🚀 Getting started

```bash
./gradlew build                # compile, ktlint and tests
cp .env.example .env
scripts/dev.sh                 # run the server on http://localhost:8080
curl -i localhost:8080/api/scopes
```

`dev.sh` runs the server with fakes for Digdir and the filtering service, from the server's `src/local`, which is not
in the image. The fake Digdir keeps everything in memory, starts from a few of Kartverket's scopes each time, and takes
any token, so a local run needs no Maskinporten client, key or Docker.

`dev.sh` is what turns `.env` into real environment variables. The server itself only reads the environment, so
starting it any other way, like an IDE run configuration or `./gradlew :maskinporten-management-rest-server:runLocal`,
means setting them yourself.

To try filtering, set `EXTERNAL_FILTERING_ENABLED=true` in `.env` and restart the server. The fake answers in place of
`EXTERNAL_FILTERING_URL`, and takes the app from the last SPIFFE URI in the `X-Forwarded-Client-Cert` header. Unknown
apps see no scopes:

| App (`<namespace>/<app>`) | Sees                                                                              |
| ------------------------- | --------------------------------------------------------------------------------- |
| `tilgangsstyring/demo`    | Scopes starting with `kartverk:tilgangsstyring/`                                  |
| `matrikkel/matrikkel-api` | `kartverk:matrikkel.read`, `kartverk:matrikkel.write` and `kartverk:adresse.read` |

Lists then need the header that Istio sets in production, so set it yourself:

```bash
curl -H 'X-Forwarded-Client-Cert: URI=spiffe://cluster.local/ns/tilgangsstyring/sa/demo' localhost:8080/api/scopes
```

The audit log is always on locally. `dev.sh` also starts [mock-oauth2-server](https://github.com/navikt/mock-oauth2-server)
on port 8081, with an Entra ID at `http://localhost:8081/entra` and a tokendings at `http://localhost:8081/tokendings`.
The `scope` you ask for picks the kind of token: `obo` (Entra on-behalf-of) or `app` (an app's own token, which is
refused) from `entra`, and `exchanged` from `tokendings`:

```bash
TOKEN=$(curl -s localhost:8081/entra/token -d grant_type=client_credentials -d client_id=demo -d client_secret=x -d scope=obo | jq -r .access_token)
curl -i -X DELETE -H "Authorization: Bearer $TOKEN" 'localhost:8080/api/scopes?scope=kartverk:tilgangsstyring/demo.read'
```

The audit line in the server's log then names the user `ola.nordmann@kartverket.no`. Set `AUDIT_ACTOR_REQUIRED=true`,
`AUDIT_READS=true` or `AUDIT_INTENT=true` in `.env` to try those settings.

---

## 🔌 API

| Endpoint                                         | What it is                                            |
| :----------------------------------------------- | :---------------------------------------------------- |
| `GET /api/scopes`                                | Lists the scopes                                      |
| `POST /api/scopes`                               | Creates a scope                                       |
| `PUT /api/scopes?scope=`                         | Updates a scope                                       |
| `DELETE /api/scopes?scope=`                      | Deletes a scope                                       |
| `GET /api/scopeaccess/orgs?scope=`               | Lists the organisations that have access to a scope   |
| `GET /api/scopeaccess/scopes?orgnr=`             | Lists the scopes an organisation has access to        |
| `GET /api/scopeaccess/changelog?scope=`          | Lists the changes to who has access to a scope        |
| `PUT /api/scopeaccess/{consumerOrgno}?scope=`    | Gives an organisation access to a scope               |
| `DELETE /api/scopeaccess/{consumerOrgno}?scope=` | Removes an organisation's access to a scope           |
| `GET /health/live`                               | Liveness probe for the platform                       |
| `GET /openapi`                                   | The OpenAPI spec as JSON                              |

The server does no authentication itself: the platform checks the calling app before a call reaches it. When
filtering is on, the server sends the caller's `X-Forwarded-Client-Cert` header, which Istio sets, to the filtering
service, which says which scopes the caller has access to.

Every call gets its own request id, a new UUID, which the server logs on every line of the call as `int_request_id`.
The caller's `X-Request-Id` header, unless it is not safe to log, is logged next to it as `ext_request_id`. The
response's `X-Request-Id` header has the caller's id, or else the server's own, so a caller can tell us which call to
look for.

The server's errors follow Problem Details ([RFC 9457](https://www.rfc-editor.org/info/rfc9457/)). They are sent
as `application/problem+json`. Their `type` is a name that says what went wrong, like
`tag:kartverket.no,2026:validation-error`, and your code can rely on it. A validation error has an `errors` list of
every field that failed. When Digdir rejects a request, the answer keeps Digdir's status, with the `type`
`tag:kartverket.no,2026:upstream-rejected` and Digdir's explanation in `detail`.

The OpenAPI spec documents every field and error. The server serves it at `GET /openapi`, and the same spec is checked
in as [`openapi.json`](maskinporten-management-rest-server/openapi.json).

---

## 📚 Using the client

### Building the client

```kotlin
val httpClient = JavaOutgoingHttpClient(
    HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    requestTimeout = Duration.ofSeconds(10),
)

val client = MaskinportenManagementClient(
    environment = DigdirEnvironment.TEST,
    clientId = "<client id>",
    kms = LocalKms.fromPem(privateKeyPem),
    certificateChainPem = certificateChainPem,
    httpClient = httpClient,
)
```

To call other URLs, give `baseUrl` and `maskinportenWellKnownUrl` instead of `environment`.

Build one client and reuse it. It gets its own tokens from Maskinporten for `idporten:scopes.read` and
`idporten:scopes.write`, with a JWT grant that carries the business certificate chain, leaf first. It reuses each token
until shortly before it expires, fetching the next one in the background. Close it when you are done with it.

If you get tokens some other way, give the client an `AccessTokenProvider` instead of `clientId`, `kms` and
`certificateChainPem`.

`LocalKms` signs with a private key you hold, in PKCS #8 PEM. To keep the key in a key management service, implement
`Kms` on it, as the server does for Cloud KMS.

### Calling Digdir

```kotlin
val scopes = client.listScopes()
val consumers = client.listScopeAccess(Scope.of("kartverk:matrikkel.read"))
client.grantScopeAccess(OrganizationNumber.of("311718371"), Scope.of("kartverk:matrikkel.read"))
```

When Digdir answers with an error, a call throws a `DigdirErrorResponseException` with Digdir's status
(`statusCode`), its answer as text (`responseBody`), and its `error_description`, else its `error` (`explanation`).
A `DigdirException` means Digdir could not be called, refused the client's own token with a `401`, or
gave an answer the client cannot read.

### HTTP client

`httpClient` takes an `OutgoingHttpClient`, an interface with one method. Use `JavaOutgoingHttpClient`, or implement
it on the HTTP client you already use. Timeouts, proxy and so on are set on that client.

> [!IMPORTANT]
> An `OutgoingHttpClient` must not follow redirects, since the calls carry tokens, and must throw an `IOException`
> when a call fails. `JavaOutgoingHttpClient` refuses a Java `HttpClient` that follows redirects.

The server connects within 2 s and waits at most 10 s per call, since Digdir can be slow.

### Environments

| Environment | Digdir's API (`baseUrl`)               | Maskinporten (`wellKnownUrl`)                                         |
| :---------- | :------------------------------------- | :-------------------------------------------------------------------- |
| `TEST`      | `https://api.test.samarbeid.digdir.no` | `https://test.maskinporten.no/.well-known/oauth-authorization-server` |
| `PROD`      | `https://api.samarbeid.digdir.no`      | `https://maskinporten.no/.well-known/oauth-authorization-server`      |

The server picks one with `DIGDIR_ENVIRONMENT`.

---

## 🔑 Environment variables

| Variable                              | Required             | Default | What it is                                                                       |
| :------------------------------------ | :------------------- | :------ | :------------------------------------------------------------------------------- |
| `DIGDIR_ENVIRONMENT`                  | yes                  | -       | Which Digdir and Maskinporten to call: `TEST` or `PROD`                          |
| `MASKINPORTEN_CLIENT_ID`              | yes                  | -       | Our Maskinporten client at Digdir                                                |
| `DIGDIR_ADMIN_CERT_CHAIN`             | yes                  | -       | The business certificate chain itself, in PEM, leaf first                        |
| `DIGDIR_ADMIN_GCP_CLOUD_KMS_KEY_PATH` | one of these two     | -       | The certificate's private key in Cloud KMS, in SKIP                              |
| `DIGDIR_ADMIN_LOCAL_KEY_PATH`         | one of these two     | -       | A file with the certificate's private key, locally                               |
| `EXTERNAL_FILTERING_ENABLED`          | no                   | `false` | Whether lists only show the scopes the calling app has access to                 |
| `EXTERNAL_FILTERING_URL`              | when filtering is on | -       | The filtering service                                                            |
| `EXTERNAL_FILTERING_CACHE_SECONDS`    | no                   | `60`    | How long the server remembers what each caller has access to. `0` turns it off   |
| `PORT`                                | no                   | `8080`  | The port the server listens on                                                   |
| `ACCESS_LOG_ENABLED`                  | no                   | `true`  | Whether the server logs one line per call                                        |
| `ACCESS_LOG_HEALTH_ENABLED`           | no                   | `false` | Whether the access log also has the calls to `/health/...`                       |
| `LOGBACK_CONFIG_FILE`                 | no                   | -       | A `logback.xml` that replaces the bundled one                                    |
| `APPLICATION_CONFIG_FILE`             | no                   | -       | An `application.yaml` that replaces the bundled one                              |
| `AUDIT_LOG_ENABLED`                   | no                   | `false` | Whether the server writes an audit log, see [Audit log](#audit-log)              |
| `AUDIT_TOKEN_ISSUERS`                 | when audit is on     | -       | The issuers of the users' tokens, as JSON                                        |
| `AUDIT_ACTOR_TOKEN_HEADER`            | no                   | `Authorization` | The header with the user's token                                         |
| `AUDIT_ACTOR_REQUIRED`                | no                   | `false` | Whether a change without a user's token is refused with 401                      |
| `AUDIT_READS`                         | no                   | `false` | Whether reads are audited too, not only changes                                  |
| `AUDIT_INTENT`                        | no                   | `false` | Whether an event is also written before Digdir is called                         |
| `AUDIT_CLOCK_SKEW_SECONDS`            | no                   | `60`    | How far the clocks of the server and the issuers may differ                      |
| `AUDIT_LOG_SINK`                      | no                   | `log`   | Where audit events go: `log`, the server's own log, or `otlp`                    |
| `AUDIT_OTLP_ENDPOINT`                 | when the sink is `otlp` | -    | The OTLP endpoint for audit events, like `http://collector:4317`                 |
| `AUDIT_OTLP_PROTOCOL`                 | no                   | `grpc`  | `grpc` or `http/protobuf`                                                        |
| `AUDIT_OTLP_RESOURCE_ATTRIBUTES`      | no                   | -       | Extra resource attributes, as `key=value,key=value`                              |

See [`.env.example`](.env.example) for more about each variable and where to get it.

`maskinporten-management-rest-server/src/main/resources/application.yaml` maps each one onto a configuration key, so
a missing required variable stops the server at startup rather than at the first request. A file in
`APPLICATION_CONFIG_FILE` replaces the bundled one rather than merging with it, so it needs every key the bundled one
has.

---

## 📝 Logging

The server logs to stdout through logback, as JSON, set up by the bundled
`maskinporten-management-rest-server/src/main/resources/logback.xml`. To replace it, point `LOGBACK_CONFIG_FILE` at
your own file. The server refuses to start if that path is not a file.

### Audit log

The audit log is off unless `AUDIT_LOG_ENABLED=true`. When it is on, every change to a scope or to who has access to
one is logged by the logger `audit`, as one line with `"log_type": "audit"` and the fields below, once Digdir has
answered or the call to it has failed. Reads are logged too when `AUDIT_READS=true`. With `AUDIT_INTENT=true`,
an event with the outcome `attempted` is also written just before Digdir is called, so a change is on record even if
the server stops before its result is logged. With `AUDIT_LOG_SINK=otlp` that holds only once the attempt has been
sent, since events still waiting to be sent are lost if the server crashes. The attempt and its result have the same
`audit.context.int_request_id`.

The server still does no authorization. A calling app that wants its users in the audit log sends a token for the
user, issued to this server: an Entra ID on-behalf-of token, or a token exchanged with
[tokendings](https://github.com/nais/tokendings). The server checks the token's signature, issuer, audience and
expiry, and refuses an invalid one with 401 before calling Digdir. A token for another app, an Entra v1 token, a
guest's token or an app's own token is refused. Without a token the change is logged with the calling app, unless
`AUDIT_ACTOR_REQUIRED=true`, which refuses it with 401. See the
[ADR](docs/adr/2026-12-02-audit-log-changes-with-a-token-for-the-user.md) for why.

`AUDIT_TOKEN_ISSUERS` is a JSON list. `${NAME}` in a value is replaced with the environment variable `NAME`, so the
values can come from a secret, like the one Azurerator makes:

```json
[
  {
    "name": "entra",
    "issuer": "${AZURE_OPENID_CONFIG_ISSUER}",
    "wellKnownUrl": "${AZURE_APP_WELL_KNOWN_URL}",
    "audiences": ["${AZURE_APP_CLIENT_ID}"],
    "subjectClaim": "oid",
    "usernameClaim": "preferred_username",
    "clientClaim": "azp",
    "requireClaims": ["scp"]
  },
  {
    "name": "tokendings",
    "issuer": "https://tokendings.example",
    "wellKnownUrl": "https://tokendings.example/.well-known/oauth-authorization-server",
    "audiences": ["<cluster>:<namespace>:maskinporten-management"],
    "clientClaim": "client_id",
    "exchangeFor": ["entra"]
  }
]
```

An issuer with `exchangeFor` exchanges tokens from the issuers it names. Its token's `idp` claim must be one of them,
and the user is read with that issuer's `subjectClaim` and `usernameClaim`. The Entra app registration must issue v2
tokens (`requestedAccessTokenVersion: 2`).

| Field                          | What it is                                                                      |
| :----------------------------- | :------------------------------------------------------------------------------ |
| `audit.event_id`               | A new UUID for each event                                                       |
| `audit.version`                | The version of these fields, `1`                                                |
| `audit.action`                 | Like `scope.created` or `scopeaccess.granted`                                   |
| `audit.outcome`                | `attempted` (before Digdir is called), `success` or `failure`                   |
| `audit.status_code`            | Digdir's status, when Digdir answered with an error                             |
| `audit.error_type`             | The type of the error, like `DigdirException`, when the call failed without an answer from Digdir |
| `audit.target.type`, `.id`     | `scope` or `organization`, and its name or number                               |
| `audit.detail.*`               | Like `consumer_orgno`, or the names (never the values) of the fields changed. Names Digdir does not know are only counted, in `unknown_fields` |
| `audit.actor.type`             | `user`, or `workload` without a token                                           |
| `audit.actor.uid`              | `<issuer name>:<subject>`, the same for a direct and an exchanged token         |
| `audit.actor.username`         | The user's name at the issuer                                                   |
| `audit.actor.auth_authority`   | The issuer the user logged in with                                              |
| `audit.actor.auth_mode`        | `direct` or `exchanged`                                                         |
| `audit.actor.via`              | The exchange issuer, for an exchanged token                                     |
| `audit.actor.client`           | The client the token was issued to                                              |
| `audit.actor.origin_client`    | The client of the original token, when it was exchanged by another              |
| `audit.actor.workload`         | The calling app, from `X-Forwarded-Client-Cert`                                 |
| `audit.context.int_request_id` | The server's own request id for the call                                        |
| `audit.context.ext_request_id` | The caller's `X-Request-Id`, when it sent one                                   |
| `audit.context.digdir_environment` | `TEST` or `PROD`                                                            |

With `AUDIT_LOG_SINK=otlp`, the events are sent to `AUDIT_OTLP_ENDPOINT` as OpenTelemetry log records instead of
being logged. Each record has the event name `audit.log`, the fields above as attributes, and a resource with
`service.name` `maskinporten-management` and the attributes in `AUDIT_OTLP_RESOURCE_ATTRIBUTES`, like
`k8s.cluster.name=atkv3-prod`. With `grpc` the endpoint is the collector's address, like `http://collector:4317`. With
`http/protobuf` it is the whole URL, like `http://collector:4318/v1/logs`. The events are sent in batches, and the
ones not yet sent are sent when the server stops. At most 2048 events wait to be sent. If the endpoint is so slow that
more are waiting, new events are dropped, and only their action and outcome are logged to `audit.failure`.

The token itself is never logged. A failure to write an event never fails a call: if writing or sending one fails, the
server logs that with the logger `audit.failure`, with only the event's id, action and outcome, or the number of
events, and the type of the error. Nothing that could name the user is logged there, and the call is answered as usual.

---

## 🧪 Testing

```bash
./gradlew build # compile, ktlint, and the tests of the client and the server
```

CI runs `./gradlew build` on every pull request.

The build fails if the checked-in `openapi.json` is stale. Regenerate it after changing the API:

```bash
./gradlew generateOpenApiSpec
```

---

## 🔗 Useful links

| Resource                             | Link                                                                    |
| :----------------------------------- | :---------------------------------------------------------------------- |
| Digdir's API for managing scopes     | https://api.samarbeid.digdir.no/swagger-ui/index.html                   |
| Managing APIs in Maskinporten        | https://docs.digdir.no/docs/idporten/oidc/oidc_api_admin_maskinporten   |
| Scopes in ID-porten and Maskinporten | https://docs.digdir.no/docs/idporten/oidc/oidc_protocol_scope           |
| Maskinporten                         | https://docs.digdir.no/docs/Maskinporten                                |

---

<div align="center">
<sub>Made by <b>Fleks-Team Tilgangsstyring</b> at Bekk, for Kartverket</sub>
</div>
