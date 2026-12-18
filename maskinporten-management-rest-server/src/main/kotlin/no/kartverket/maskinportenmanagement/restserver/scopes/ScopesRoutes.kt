package no.kartverket.maskinportenmanagement.restserver.scopes

import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.openapi.describe
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.ExperimentalKtorApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import no.kartverket.maskinportenmanagement.client.MaskinportenManagementClient
import no.kartverket.maskinportenmanagement.restserver.RequestInput
import no.kartverket.maskinportenmanagement.restserver.audit.Audit
import no.kartverket.maskinportenmanagement.restserver.audit.AuditTarget
import no.kartverket.maskinportenmanagement.restserver.clientCertificate
import no.kartverket.maskinportenmanagement.restserver.config.externalFiltering
import no.kartverket.maskinportenmanagement.restserver.filtering.ExternalFiltering
import no.kartverket.maskinportenmanagement.restserver.filtering.allowedBy
import no.kartverket.maskinportenmanagement.restserver.jsonBody
import no.kartverket.maskinportenmanagement.restserver.noQuery
import no.kartverket.maskinportenmanagement.restserver.scopeJson
import no.kartverket.maskinportenmanagement.restserver.scopeQueryParameter

@OptIn(ExperimentalKtorApi::class)
internal fun Route.scopes(client: MaskinportenManagementClient, externalFiltering: ExternalFiltering, audit: Audit) {
    get("/api/scopes") {
        val input = RequestInput()
        val certificate by input.clientCertificate(call, required = externalFiltering.isOn)
        input.requireValid()
        val (filter, scopes) = audit.read(call, "scope.listed", AuditTarget.scopes) {
            externalFiltering.filterFor(certificate) to client.listScopes()
        }
        call.respond(scopes.allowedBy(filter) { it.name }.map(ScopeDetails::from))
    }.describe(scopesListOperation)

    post("/api/scopes") {
        val input = RequestInput()
        input.noQuery(call)
        val scope by input.scopeJson(call)
        input.requireValid()
        val created = audit.write(call, "scope.created", AuditTarget.scope(scope.name())) { client.createScope(scope.value) }
        call.respond(ScopeDetails.from(created))
    }.describe(scopeCreateOperation)

    put("/api/scopes") {
        val input = RequestInput()
        val scope by input.scopeQueryParameter(call)
        val body = call.jsonBody()
        input.requireValid()
        val updated = audit.write(call, "scope.updated", AuditTarget.scope(scope), fieldsIn(body)) { client.updateScope(scope, body) }
        call.respond(ScopeDetails.from(updated))
    }.describe(scopeUpdateOperation)

    delete("/api/scopes") {
        val input = RequestInput()
        val scope by input.scopeQueryParameter(call)
        input.requireValid()
        val deleted = audit.write(call, "scope.deleted", AuditTarget.scope(scope)) { client.deleteScope(scope) }
        call.respond(ScopeDetails.from(deleted))
    }.describe(scopeDeleteOperation)
}

// Names the fields an update sends, but never their values. The names come from the caller, so only Digdir's are
// named, and the others are counted, since they could hold anything
private fun fieldsIn(body: String): Map<String, String> {
    val names = runCatching { Json.parseToJsonElement(body).jsonObject.keys }.getOrNull() ?: return emptyMap()
    val (known, unknown) = names.partition { it in ScopeJson.FIELDS }
    return buildMap {
        put("fields", known.sorted().joinToString(","))
        if (unknown.isNotEmpty()) put("unknown_fields", unknown.size.toString())
    }
}
