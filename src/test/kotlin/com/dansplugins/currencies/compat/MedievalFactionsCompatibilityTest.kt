package com.dansplugins.currencies.compat

import com.dansplugins.currencies.compat.MedievalFactionsCompatibility.Verdict
import com.dansplugins.currencies.compat.MedievalFactionsCompatibility.Version
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MedievalFactionsCompatibilityTest {

    @Test
    fun `reads the leading version number`() {
        assertEquals(Version(11, 2, 0), MedievalFactionsCompatibility.parse("11.2.0"))
        assertEquals(Version(11, 2, 0), MedievalFactionsCompatibility.parse("11.2.0-SNAPSHOT"))
        assertEquals(Version(5, 8, 1), MedievalFactionsCompatibility.parse("v5.8.1"))
        assertEquals(Version(12, 0, 0), MedievalFactionsCompatibility.parse("12"))
        assertEquals(Version(4, 6, 4), MedievalFactionsCompatibility.parse("4.6.4.2"))
        assertNull(MedievalFactionsCompatibility.parse("dev"))
        assertNull(MedievalFactionsCompatibility.parse(null))
    }

    /** Every release the linkage check has covered (scripts/check_mf_linkage.py), and patches of the newest. */
    @ParameterizedTest
    @ValueSource(strings = ["5.5.0", "5.8.1", "6.1.0", "7.0.0", "8.0.0", "9.0.0", "10.0.0", "10.2.0", "11.0.0", "11.1.1", "11.2.0", "11.2.5", "11.2.0-SNAPSHOT"])
    fun `checked releases are supported`(version: String) {
        assertEquals(Verdict.Supported, MedievalFactionsCompatibility.check(version))
    }

    @ParameterizedTest
    @ValueSource(strings = ["5.4.0", "5.0.0", "4.6.4.2", "3.6.2", "1.7"])
    fun `releases older than 5_5_0 are unsupported`(version: String) {
        val verdict = MedievalFactionsCompatibility.check(version)

        assertInstanceOf(Verdict.Unsupported::class.java, verdict)
        assertTrue((verdict as Verdict.Unsupported).reason.contains("older than 5.5.0"), verdict.reason)
    }

    @ParameterizedTest
    @ValueSource(strings = ["11.3.0", "12.0.0", "20.1"])
    fun `newer releases are allowed with a warning`(version: String) {
        val verdict = MedievalFactionsCompatibility.check(version)

        assertInstanceOf(Verdict.Untested::class.java, verdict)
        assertTrue((verdict as Verdict.Untested).reason.contains("newer than 11.2.0"), verdict.reason)
    }

    @Test
    fun `an unreadable version is allowed with a warning`() {
        assertInstanceOf(Verdict.Untested::class.java, MedievalFactionsCompatibility.check("dev-build"))
    }
}
