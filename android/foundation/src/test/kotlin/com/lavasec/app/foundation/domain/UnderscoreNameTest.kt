package com.lavasec.app.foundation.domain

import com.lavasec.app.foundation.dns.DnsDecision
import com.lavasec.app.foundation.dns.DnsMessage
import com.lavasec.app.foundation.dns.dnsQuery
import com.lavasec.app.foundation.filter.BlocklistParser
import com.lavasec.app.foundation.filter.DomainRuleSet
import com.lavasec.app.foundation.filter.FilterAction
import com.lavasec.app.foundation.filter.FilterSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Names with underscores: service names such as `_https._tcp`, and ordinary sites that use one. Port
 * of iOS `UnderscoreNameTests`. One rule covers lookups and lists, because a name that only the
 * lookup accepted would pass a list that blocks it.
 */
class UnderscoreNameTest {
    private val names = listOf(
        "_https._tcp.example.com", "_dmarc.example.com", "my_shop.example.com",
        "ends_.example.com", "xn--bcher-kva._domainkey.example.com",
    )

    @Test
    fun `lists and lookups accept the same names`() {
        for (name in names) {
            val query = dnsQuery(name.uppercase())
            assertEquals(name, DnsMessage.parseQuestion(query).normalizedDomain)
            for (line in listOf(name, "0.0.0.0 $name", "||$name^", "address=/$name/0.0.0.0")) {
                val parsed = BlocklistParser().parse(line.byteInputStream())
                assertTrue(line, parsed.diagnostics.isEmpty())
                assertEquals(line, FilterAction.BLOCK, FilterSnapshot(blockRules = parsed.ruleSet).decide(name).action)
                assertTrue(line, DnsDecision.evaluate(query, FilterSnapshot(blockRules = parsed.ruleSet)) is DnsDecision.Respond)
            }
        }
    }

    @Test
    fun `every question type reaches the filter`() {
        for (type in listOf(1, 12, 16, 28, 33, 64, 65)) {
            assertEquals(type, DnsMessage.parseQuestion(dnsQuery("_ldap._tcp.example.com", type)).rawRecordType)
        }
    }

    @Test
    fun `a service name follows the rule for its site`() {
        val site = BlocklistParser().parse("||example.com^".byteInputStream()).ruleSet
        val snapshot = FilterSnapshot(blockRules = site)
        assertEquals(FilterAction.BLOCK, snapshot.decide("_https._tcp.example.com").action)
        assertEquals(FilterAction.ALLOW, snapshot.decide("_https._tcp.example.org").action)
    }

    @Test
    fun `other invalid names are still refused`() {
        for (name in listOf(
            "_tcp", "wpad", "-_a.example.com", "_a-.example.com", "a b.example.com", "a*b.example.com",
            "_a..example.com", "_a/b.example.com", "_".repeat(64) + ".example.com",
        )) {
            assertTrue(name, runCatching { DomainName.parse(name) }.exceptionOrNull() is DomainValidationException)
        }
    }
}
