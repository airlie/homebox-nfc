package io.github.homeboxnfc

import io.github.homeboxnfc.data.Versions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionsTest {
    @Test fun newerRelease() {
        assertTrue(Versions.isNewer("0.5.1", "0.5.0"))
        assertTrue(Versions.isNewer("v0.10.0", "0.9.3"))
        assertTrue(Versions.isNewer("1.0", "0.9.9"))
        assertTrue(Versions.isNewer("0.6.0", "0.5.0-dev.local3"))
    }

    @Test fun sameOrOlder() {
        assertFalse(Versions.isNewer("0.5.0", "0.5.0"))
        assertFalse(Versions.isNewer("0.4.1", "0.5.0"))
        assertFalse(Versions.isNewer("0.5", "0.5.0"))
        // A test build counts as its release.
        assertFalse(Versions.isNewer("0.5.0", "0.5.0-dev.17"))
        assertFalse(Versions.isNewer("0.5.0", "0.5.0-local"))
        assertFalse(Versions.isNewer("", "0.5.0"))
    }

    @Test fun releaseNotes() = assertEquals(
        "What's Changed\n• Erase tags\n\nNew Contributors",
        Versions.plainNotes(
            "## What's Changed\n* Erase tags by @someone in https://github.com/x/y/pull/3\n\n\n" +
                "## New Contributors\n**Full Changelog**: https://github.com/x/y/compare/a...b",
        ),
    )
}
