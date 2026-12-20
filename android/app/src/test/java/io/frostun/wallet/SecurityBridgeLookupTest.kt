package io.frostun.wallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bridge finds the generated UniFFI functions by name. Functions with
 * unsigned parameters have mangled JVM names; these tests run against the
 * bindings compiled into this build, so a lookup that misses them fails here
 * instead of on a phone.
 */
class SecurityBridgeLookupTest {
    @Test
    fun mangledNamesMatchTheirKotlinName() {
        assertTrue(SecurityBridge.jvmNameMatches("identityLoad", "identityLoad"))
        assertTrue(SecurityBridge.jvmNameMatches("dkgRunAuthenticatedBootstrap-d8ESq_o", "dkgRunAuthenticatedBootstrap"))
        assertTrue(SecurityBridge.jvmNameMatches("distributedSignStartPczt-Jwak5yQ", "distributedSignStartPczt"))
    }

    @Test
    fun otherFunctionsDoNotMatch() {
        assertFalse(SecurityBridge.jvmNameMatches("dkgRun-UITRLjs", "dkgRunAuthenticated"))
        assertFalse(SecurityBridge.jvmNameMatches("distributedSignStartPczt-Jwak5yQ", "distributedSignStart"))
        assertFalse(SecurityBridge.jvmNameMatches("identityLoadAll", "identityLoad"))
    }

    @Test
    fun everyRosterBoundCallIsFoundInTheBindings() {
        assertTrue("identity", SecurityBridge.identityAvailable())
        assertTrue("bootstrap DKG", SecurityBridge.bootstrapAvailable())
        assertTrue("roster", SecurityBridge.rosterAvailable())
        assertTrue("PCZT start", SecurityBridge.pcztStartAvailable())
        assertTrue("peek/commit/reject", SecurityBridge.peekAvailable())
        assertTrue("inspect", SecurityBridge.inspectAvailable())
    }
}
