package com.lavasec.app.foundation.domain

import com.ibm.icu.text.IDNA
import com.ibm.icu.util.ICUException

/** Version-pinned non-transitional UTS46 conversion compatible with the pinned iOS URL host path. */
internal object IdnaHostCanonicalizer {
    fun toAscii(host: String): String = convert(UTS46, host)

    /**
     * Keeps ASCII that a hostname may not hold, such as an underscore beside a converted label. iOS
     * converts names this way too. The caller must check every label itself.
     */
    fun toAsciiForDns(name: String): String = convert(UTS46_FOR_DNS, name)

    private fun convert(converter: IDNA, host: String): String {
        val output = StringBuilder(host.length)
        val info = IDNA.Info()
        try {
            converter.nameToASCII(host, output, info)
        } catch (error: ICUException) {
            throw IllegalArgumentException("ICU could not canonicalize hostname", error)
        }
        require(!info.hasErrors()) { "Invalid UTS46 hostname: ${info.errors}" }
        return output.toString()
    }

    private const val OPTIONS = IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.CHECK_BIDI or IDNA.CHECK_CONTEXTJ
    private val UTS46 = IDNA.getUTS46Instance(OPTIONS or IDNA.USE_STD3_RULES)
    private val UTS46_FOR_DNS = IDNA.getUTS46Instance(OPTIONS)
}
