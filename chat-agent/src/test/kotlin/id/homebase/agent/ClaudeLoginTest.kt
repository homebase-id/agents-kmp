package id.homebase.agent

import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaudeLoginTest {
    private val utc = ZoneId.of("UTC")

    @Test
    fun authCommandRunsAsTheBrainUser() {
        assertEquals("sudo -E -H -u brain env PATH=\"\$PATH\" claude auth", brainAuthCommand("sudo -E -H -u brain env PATH=\"\$PATH\" claude -p {session} --model opus"))
        assertEquals("claude auth", brainAuthCommand("claude"))
        assertNull(brainAuthCommand("my-brain.sh"))
        assertNull(brainAuthCommand(null))
    }

    @Test
    fun parsesStatus() {
        assertEquals(BrainAuth(false, null), parseBrainAuth("""{"loggedIn": false, "authMethod": "none", "loginExpiresAt": null}"""))
        assertEquals(BrainAuth(true, 1_800_000_000_000), parseBrainAuth("""noise {"loggedIn": true, "loginExpiresAt": 1800000000000}"""))
        assertEquals(BrainAuth(true, 1_800_000_000_000), parseBrainAuth("""{"loggedIn": true, "loginExpiresAt": 1800000000}"""))
        assertEquals(BrainAuth(true, 1_800_000_000_000), parseBrainAuth("""{"loggedIn": true, "loginExpiresAt": "2027-01-15T08:00:00Z"}"""))
        assertNull(parseBrainAuth("Failed to authenticate"))
    }

    @Test
    fun warnsOnlyNearExpiryOrWhenLoggedOut() {
        val now = 1_000_000_000_000L
        assertNull(loginWarning(null, now, utc))
        assertNull(loginWarning(BrainAuth(true, null), now, utc))
        assertNull(loginWarning(BrainAuth(true, now + LOGIN_WARN_BEFORE_MS + 1), now, utc))
        assertTrue(loginWarning(BrainAuth(true, now + LOGIN_WARN_BEFORE_MS - 1), now, utc)!!.contains("expires"))
        assertTrue(loginWarning(BrainAuth(false, null), now, utc)!!.contains("expired"))
    }

    @Test
    fun recognisesCommandAndCode() {
        assertTrue(isLoginCommand("claude login", "steve"))
        assertTrue(isLoginCommand("@Steve Claude login!", "steve"))
        assertFalse(isLoginCommand("please do the claude login", "steve"))
        assertTrue(looksLikeLoginCode("  abcDEF123456789_-xyz#state0123456789 "))
        assertFalse(looksLikeLoginCode("thanks, done"))
    }
}

class ExitDetailTest {
    @Test
    fun saysWhyTheBrainFailed() {
        assertEquals("boom", exitDetail("boom\nmore", "anything"))
        assertEquals("rate limited", exitDetail("", """{"type":"system"}""" + "\n" + """{"type":"result","is_error":true,"result":"rate limited"}"""))
        assertEquals("Error: unknown option '--foo'", exitDetail("", "Error: unknown option '--foo'\n"))
        assertEquals("", exitDetail("", ""))
        assertTrue("claude login" in exitDetail("", "Failed to authenticate: this login reached its time limit. Run `claude auth login` to sign in again"))
    }
}
