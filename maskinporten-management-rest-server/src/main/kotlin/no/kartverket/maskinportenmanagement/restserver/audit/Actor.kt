package no.kartverket.maskinportenmanagement.restserver.audit

internal enum class ActorType(val value: String) {
    USER("user"),
    WORKLOAD("workload"),
}

internal enum class AuthMode(val value: String) {
    DIRECT("direct"),
    EXCHANGED("exchanged"),
}

// uid is "<issuer name>:<subject>", so the same user has the same uid whether the token was exchanged or not
internal data class Actor(
    val type: ActorType,
    val uid: String? = null,
    val username: String? = null,
    val authAuthority: String? = null,
    val authMode: AuthMode? = null,
    val via: String? = null,
    val client: String? = null,
    val originClient: String? = null,
    val workload: String? = null,
) {
    companion object {
        fun workload(workload: String?) = Actor(type = ActorType.WORKLOAD, workload = workload)
    }
}
