# Log our own request id apart from the caller's

## Status

Proposed

## Context

Every line logged during a call has had a `request_id` from the MDC. It is the caller's `X-Request-Id` header, or a new
UUID when the header is missing or not safe to log, and it is sent back in the response's `X-Request-Id`, so a caller
can tell us which call to look for.

The value is therefore chosen by the caller whenever it sends one, and nothing makes it unique. A caller can send the
same id on every call, and a caller that retries a failed call often sends the same id again. The audit log needs an
id that is unique to each call, to join the `attempted` event written before Digdir is called to the `success` or
`failure` event written after it, see [the audit log ADR](2026-12-02-audit-log-changes-with-a-token-for-the-user.md).
With a caller's id, a retry could hide an attempt that never got a result.

## Decision

Rename `request_id` to `ext_request_id`, and introduce `int_request_id`, which the server always generates itself, as
a new UUID for each call. Both are put in the MDC, so they are on every line logged during a call, and in the audit
events as `audit.context.int_request_id` and `audit.context.ext_request_id`. `ext_request_id` is left out when the
caller sends no `X-Request-Id`, or one that is not safe to log.

The response's `X-Request-Id` keeps its meaning: the caller's id when it sent a safe one, or else the server's own,
which is now `int_request_id`.

## Consequences

- Every call has an id the caller cannot choose, so audit events and log lines can be joined on it, also when a
  caller reuses its own id.
- A caller can still find its call in the logs by the id it sent, through `ext_request_id`.
- The REST API is unchanged: callers get the same `X-Request-Id` back as before.
- `request_id` disappears from every log line. Searches, dashboards and alerts that use it must move to
  `ext_request_id` or `int_request_id`. `ext_request_id` is missing on calls without a safe `X-Request-Id`, where
  `request_id` used to have the generated id, so a search for any call's id should use `int_request_id`.
- Each line has one more field.

## References

- [Audit log changes with a token for the user, issued to this server](2026-12-02-audit-log-changes-with-a-token-for-the-user.md)
- [Log JSON with logstash-logback-encoder](2026-10-21-log-json-with-logstash-logback-encoder.md), which names `request_id`
  as a top-level field
