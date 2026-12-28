package com.lavasec.app.foundation.dns

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResolverDiscoveryLookupTest {
    @Test
    fun `only the reserved zone matches`() {
        for (name in listOf("_dns.resolver.arpa", "_DNS.Resolver.ARPA", "resolver.arpa", "other.resolver.arpa")) {
            for (type in listOf(1, 28, 64)) {
                assertTrue(name, ResolverDiscoveryLookup.matches(DnsMessage.parseQuestion(dnsQuery(name, type))))
            }
        }
        for (name in listOf(
            "ipv4only.arpa", "myresolver.arpa", "resolver.arpa.example.com", "_dns.example.com", "1.0.0.10.in-addr.arpa",
        )) {
            val query = dnsQuery(name, 64)
            val question = DnsMessage.parseQuestion(query)
            assertFalse(name, ResolverDiscoveryLookup.matches(question))
            assertNull(name, ResolverDiscoveryLookup.answer(query, question))
        }
    }

    @Test
    fun `the answer offers no server and may be remembered for a minute`() {
        for (type in listOf(1, 28, 64)) {
            val query = dnsQuery("_dns.resolver.arpa", type)
            val question = DnsMessage.parseQuestion(query)
            val answer = checkNotNull(ResolverDiscoveryLookup.answer(query, question))
            assertEquals(0x1234, answer.readUInt16(0))
            assertEquals("authoritative, and the name exists", 0x8580, answer.readUInt16(2))
            assertEquals(1, answer.readUInt16(4))
            assertEquals("no answer records", 0, answer.readUInt16(6))
            assertEquals("an SOA, so the device stops asking", 1, answer.readUInt16(8))
            assertEquals(0, answer.readUInt16(10))
            val questionBytes = question.questionBytes(query)
            assertArrayEquals(questionBytes, answer.copyOfRange(12, 12 + questionBytes.size))
            val soa = 12 + questionBytes.size
            // The owner points at "resolver.arpa" inside the question: after the header and "_dns".
            assertEquals(0xc000 or (12 + 5), answer.readUInt16(soa))
            assertEquals(6, answer.readUInt16(soa + 2))
            assertEquals(1, answer.readUInt16(soa + 4))
            assertEquals(60L, answer.readUInt32(soa + 6))
            assertEquals(answer.size, soa + 12 + answer.readUInt16(soa + 10))
            assertEquals("the negative TTL", 60L, answer.readUInt32(answer.size - 4))
        }
    }
}
