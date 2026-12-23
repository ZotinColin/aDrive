package io.github.wlyzqm.adrive

import org.junit.Assert.assertEquals
import org.junit.Test

class AboutTest {
    @Test fun comparesStableVersionsByNumberAndStopsAtFirstDifference() {
        fun check(current: String, tag: String) = checkRelease(current, """{"tag_name":"$tag"}""")
        assertEquals(ReleaseCheck.Available("0.1.4"), check("0.1.3", "v0.1.4"))
        assertEquals(ReleaseCheck.Available("0.10.0"), check("0.9.8", "v0.10.0"))
        assertEquals(ReleaseCheck.Available("1.0.0"), check("0.12.99", "1.0.0"))
        assertEquals(ReleaseCheck.Current, check("0.1.4", "v0.1.4"))
        assertEquals(ReleaseCheck.Current, check("1.0.0", "v0.99.99"))
    }

    @Test fun rejectsInvalidOrUnpublishedReleases() {
        val invalid = listOf(
            "", "invalid", "{}", """{"tag_name":"v0.1"}""", """{"tag_name":"v0.01.5"}""",
            """{"tag_name":"v1.0.0-rc.1"}""", """{"tag_name":"v1.0.0","draft":true}""",
            """{"tag_name":"v1.0.0","prerelease":true}""", """{"tag_name":"v1.0.0/extra"}"""
        )
        for (response in invalid) {
            assertEquals(ReleaseCheck.Unavailable, checkRelease("0.1.4", response))
        }
    }

    @Test fun updateContainsOnlyTheValidatedVersion() {
        val response = """{"tag_name":"v0.1.5","html_url":"https://example.org/other","assets":[{}]}"""
        assertEquals(ReleaseCheck.Available("0.1.5"), checkRelease("0.1.4", response))
    }
}
