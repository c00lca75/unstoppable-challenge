package io.frostun.wallet

import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A prompt that unlocks a Keystore key (CryptoObject) must not offer Class 2
 * biometrics: AndroidX rejects that combination, and the sealing key only
 * accepts strong biometrics or the device credential. Found on an Android 11
 * emulator, where every crypto-bound prompt failed.
 */
class BiometricGateTest {
    @Test
    fun cryptoPromptsAskForStrongBiometricsOrTheDeviceCredential() {
        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, BiometricGate.authenticatorsFor(30, crypto = true))
        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, BiometricGate.authenticatorsFor(34, crypto = true))
        assertEquals(BIOMETRIC_STRONG, BiometricGate.authenticatorsFor(29, crypto = true))
    }

    @Test
    fun cryptoPromptsNeverIncludeWeakOnlyBits() {
        for (sdk in 24..35) {
            val a = BiometricGate.authenticatorsFor(sdk, crypto = true)
            assertEquals("sdk $sdk", 0, a and BIOMETRIC_WEAK and BIOMETRIC_STRONG.inv())
        }
    }

    @Test
    fun plainPromptsKeepTheEarlierBehaviour() {
        assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, BiometricGate.authenticatorsFor(30, crypto = false))
        assertEquals(BIOMETRIC_WEAK, BiometricGate.authenticatorsFor(29, crypto = false))
    }
}
