package com.lagradost.cloudstream3.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class UpdateSecurityGateTest {

    @Before
    fun setup() {
        UpdateSecurityGate.lockGate()
    }

    @Test
    fun `test initial state is locked`() {
        assertEquals(UpdateSecurityGate.GateStatus.LOCKED, UpdateSecurityGate.getStatus())
    }

    @Test
    fun `test requestUpdateChallenge transitions to challenge issued`() {
        val nonce = UpdateSecurityGate.requestUpdateChallenge()
        assertNotNull(nonce)
        assertTrue(nonce.isNotBlank())
        assertEquals(UpdateSecurityGate.GateStatus.CHALLENGE_ISSUED, UpdateSecurityGate.getStatus())
    }

    @Test
    fun `test lockGate resets gate to locked`() {
        UpdateSecurityGate.requestUpdateChallenge()
        UpdateSecurityGate.lockGate()
        assertEquals(UpdateSecurityGate.GateStatus.LOCKED, UpdateSecurityGate.getStatus())
    }

    @Test
    fun `test authorization token expiry logic`() {
        val freshToken = UpdateSecurityGate.GateAuthorizationToken(
            rawToken = "mock_token_fresh",
            fileHash = "mock_hash",
            packageName = "com.lagradost.cloudstream3",
            certFingerprint = "mock_cert",
            versionCode = 1001L,
            authorizedFile = File("/mock/path.apk"),
            issuedAt = System.currentTimeMillis() - 60_000L // 1 minute ago (valid for 15 mins)
        )
        org.junit.Assert.assertFalse(freshToken.isExpired())

        val expiredToken = UpdateSecurityGate.GateAuthorizationToken(
            rawToken = "mock_token_expired",
            fileHash = "mock_hash",
            packageName = "com.lagradost.cloudstream3",
            certFingerprint = "mock_cert",
            versionCode = 1001L,
            authorizedFile = File("/mock/path.apk"),
            issuedAt = System.currentTimeMillis() - 1_000_000L // ~16.6 mins ago (> 15 mins limit)
        )
        assertTrue(expiredToken.isExpired())
    }

    @Test
    fun `test Ed25519 manifest signature rejects empty or compromised RFC8032 key`() {
        val fakeSig = "a".repeat(128)
        val testVectorKey = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        val validShapeKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        org.junit.Assert.assertFalse(UpdateSecurityGate.isManifestSignatureRequired(""))
        org.junit.Assert.assertFalse(UpdateSecurityGate.isManifestSignatureRequired(testVectorKey))
        org.junit.Assert.assertTrue(UpdateSecurityGate.isManifestSignatureRequired(validShapeKey))

        org.junit.Assert.assertFalse(
            UpdateSecurityGate.verifyUpdateManifestSignature("SHA256SUMS", fakeSig, "")
        )
        org.junit.Assert.assertFalse(
            UpdateSecurityGate.verifyUpdateManifestSignature("SHA256SUMS", fakeSig, testVectorKey)
        )
        org.junit.Assert.assertFalse(
            UpdateSecurityGate.verifyUpdateManifestSignature("SHA256SUMS", "short", validShapeKey)
        )
    }
}
