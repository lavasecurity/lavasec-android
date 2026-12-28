package com.lavasec.app.foundation.dns

/**
 * The lookup that asks a resolver to name an encrypted server to use in its place.
 *
 * A device asks `_dns.resolver.arpa` whether the server it was given has an encrypted equivalent, and
 * may then send its lookups there directly (RFC 9462). Lava is that server, and has none. Passing on
 * the public resolver's answer would name a server that does not filter, so Lava answers the whole
 * zone itself. RFC 9462 asks the same of any forwarder (sections 6.1 and 6.4).
 *
 * The callers answer before the pause and the filter, because neither may let a device be pointed at
 * a resolver that Lava does not filter: it could keep using that one after a pause ends. Port of iOS
 * `ResolverDiscoveryLookup`.
 */
object ResolverDiscoveryLookup {
    private const val ZONE = "resolver.arpa"
    private const val TTL_SECONDS = 60L

    /** Whether [question] is about the reserved zone, whatever type it asks for. */
    fun matches(question: DnsQuestion): Boolean =
        question.normalizedDomain == ZONE || question.normalizedDomain.endsWith(".$ZONE")

    /** "No such record", which tells the device that no other server was offered. Null for other names. */
    fun answer(query: ByteArray, question: DnsQuestion): ByteArray? =
        if (matches(question)) DnsMessage.noRecordResponse(query, question, TTL_SECONDS) else null
}
