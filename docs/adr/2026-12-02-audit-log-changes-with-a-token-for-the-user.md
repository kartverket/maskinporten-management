# Audit log changes with a token for the user, issued to this server

Status: proposed  
Deciders: Team Tilgangsstyring (to be confirmed)

## Context and Problem Statement

The server changes scopes and who has access to them in Digdir, on behalf of the apps that call it. The platform
checks which app calls, and the server logs that app as `workload`, see
[the ADR on the calling workload](2026-10-21-log-the-calling-workload-from-x-forwarded-client-cert.md). Today every
caller is a user-facing app, so the person who made a change is known only to the calling app. To answer "who gave
this organisation access to this scope?", the server needs to log the user too.

The project is open source, so the audit log must be opt-in and must not assume Kartverket's identity providers. The
server does no authorization, and audit logging must not change that. How should a calling app tell the server who
its user is, and what should the server check before it writes that into an audit log?

## Decision Drivers

* An audit log must not name a user the calling app made up, or one whose token was taken from another app.
* It must be opt-in and generic: any OIDC issuer, set up only through environment variables.
* Values from a platform secret, like the one Azurerator makes for an Entra ID app registration, must be usable.
* A direct Entra ID token and a token exchanged with tokendings must name the same user the same way.
* It must not become authorization: the platform still decides which apps may call.
* Calls that do not send a token must keep working, unless the operator asks for a token.

## Considered Options

* A token for the user, issued to this server (Entra ID on-behalf-of or tokendings), checked by the server
* The user's own token, as the calling app got it, with the calling app's audience
* Headers with the user's claims, set by the calling app or the platform
* No user, only the calling workload (today)

## Decision Outcome

Chosen option: "A token for the user, issued to this server", because it is the only option where the server itself
can check that the user's identity was meant for it, and both Entra ID and tokendings already give such tokens.

The calling app sends the token in `Authorization` (or `AUDIT_ACTOR_TOKEN_HEADER`) as `Bearer <token>`. The server
checks it before it calls Digdir, against the issuers in `AUDIT_TOKEN_ISSUERS`:

* It is a JWT signed with RS256 by a key from the issuer's JWKS, found through its well-known URL.
* `iss` is exactly a configured issuer, and the issuer's metadata names that same issuer.
* `aud` is one of the issuer's `audiences`, which are this server's identities at the issuer.
* `exp` and `iat` are there, and `exp` and `nbf` hold within `AUDIT_CLOCK_SKEW_SECONDS`.
* It has the issuer's subject, username and client claims, and its `requireClaims`. For Entra ID, `scp` is required,
  which leaves out an app's own token (client credentials), since only a user's token has `scp`.
* A direct token's `idp`, if any, is its own issuer. Entra ID sets `idp` to another tenant for a guest, so a guest's
  token is refused.
* An exchanged token's `idp` is an issuer its exchange issuer lists in `exchangeFor`. The user is read with that
  issuer's claims, so `audit.actor.uid` is `entra:<oid>` for both a direct and an exchanged token. The original
  issuer's `requireClaims` must hold for the exchanged token too.

A token that fails any check is a 401 with `WWW-Authenticate: Bearer`, whether or not a token is required, since a
caller that sends a broken token should learn about it. An issuer out of reach is a 502. Without a token, a change is
logged with the calling workload as the actor, or refused with 401 when `AUDIT_ACTOR_REQUIRED=true`.

`${NAME}` in a string value of `AUDIT_TOKEN_ISSUERS` is replaced with the environment variable `NAME` after the JSON
is parsed, so a value from a secret is always taken as text and cannot change the JSON. A reference to a variable
that is not set stops the server at startup.

Only Entra ID v2 tokens are supported. A v1 token has the issuer `https://sts.windows.net/<tenant>/` and other claims,
so it does not match the configured issuer and is refused. The app registration must have
`requestedAccessTokenVersion: 2`.

By default the sink is the server's own log, through the logger `audit` with `"log_type": "audit"`, so it reaches the
same place as the other logs. With `AUDIT_LOG_SINK=otlp` the events are sent as OpenTelemetry log records to an OTLP
endpoint instead, for an operator who keeps audit logs apart from the other logs.

Writing an event is best effort, and a failure to write one never fails a call. A refused token or an issuer out of
reach still does, since it is checked before Digdir is called. Every call to Digdir is followed by a `success` or
`failure` event, and with `AUDIT_INTENT=true` it is also preceded by an `attempted` event, so a change is on record
even if the server stops before its result is logged. With the OTLP sink that holds only once the attempt has been
sent, since events are queued in memory and lost if the server crashes. The OTLP exporter retries a failed batch for a
short while, but the server keeps no state, so an event that still cannot be written is not kept for a later retry.
Instead the failure is logged to `audit.failure` without anything that could name the user. Refusing the
call instead would make the audit log's backend a dependency of every change, and once Digdir has made a change,
answering with an error would only make the caller try it again.

### Positive Consequences

* The audit log names the user with an identity the server checked, and that was issued for this server.
* It works with any OIDC issuer, so other users of the project can turn it on with their own.
* The calling app only needs an on-behalf-of or exchange call it can cache, and only for changes.
* Nothing changes for an operator who leaves it off.

### Negative Consequences

* A calling app must get a token for this server, so it needs an app registration or a tokendings client.
* The server depends on the issuers being reachable for changes that send a token, until their keys are cached.
* tokendings does not check the audience of the token it exchanges, so an exchanged token says only that the
  exchanging app had a token for that user. The server trusts tokendings and the apps it lets exchange.
* An app's own token is refused, so jobs without a user are logged only as their workload.
* Refused tokens are not audited, only answered with 401 and logged as one info line.
* An event can be lost when the audit log's backend is down or the server stops, and only `audit.failure` shows it.

## Pros and Cons of the Options

### A token for the user, issued to this server

* Good, because `aud` shows the token was meant for this server, so it cannot be replayed from another app.
* Good, because both Entra ID on-behalf-of and tokendings already issue such tokens.
* Good, because the user is named the same way however the token was got.
* Bad, because the calling app must do an extra token call.

### The user's own token, with the calling app's audience

* Good, because the calling app need not get another token.
* Bad, because any app that gets a user's token could send it, so the server cannot tell whether the app it came
  from is the one calling. Matching `aud` or `azp` to the workload's SPIFFE ID does not work in general, since an app
  registration is not named after the workload.
* Bad, because the server would accept tokens meant for others, which goes against OAuth 2.0 practice
  ([RFC 9700](https://www.rfc-editor.org/info/rfc9700/)).

### Headers with the user's claims

* Good, because it is simple for the calling app.
* Bad, because the server cannot check anything: a calling app can name any user.
* Bad, because the platform has no such headers today, and the server would depend on it if it got them.

### No user, only the calling workload

* Good, because it needs nothing.
* Bad, because it does not say who made a change.

## Addendum

Left for later, when there is a need: issuers that only exchange (no `audiences` of their own), limiting which
original clients an exchanged token may come from (`allowedOriginClients`), requiring scopes (`requiredScopes`),
allowing an app's own token (`allowAppTokens`), checking that the token's client is the calling
workload, and auditing refused tokens.

## References

* [tokendings](https://github.com/nais/tokendings)
* [Microsoft identity platform access tokens](https://learn.microsoft.com/en-us/entra/identity-platform/access-tokens)
* [mock-oauth2-server](https://github.com/navikt/mock-oauth2-server), used for local runs and tests
