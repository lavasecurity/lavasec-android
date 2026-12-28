package com.lavasec.app.security

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import com.lavasec.app.foundation.biometrics.BiometricAvailability
import com.lavasec.app.foundation.biometrics.BiometricKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import org.robolectric.shadows.ShadowFingerprintManager

/** API 28 and 29 read the legacy fingerprint service, which the compile SDK no longer has. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class AndroidBiometricAuthenticatorPortTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    private fun fingerprint(hardware: Boolean, enrolled: Int) {
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_FINGERPRINT, hardware)
        val type = Class.forName("android.hardware.fingerprint.FingerprintManager")
        Shadow.extract<ShadowFingerprintManager>(context.getSystemService(type)).apply {
            setIsHardwareDetected(hardware)
            setDefaultFingerprints(enrolled)
        }
    }

    private fun availability() = AndroidBiometricAuthenticatorPort(context) { null }.availability()

    @Test
    fun `API 28 offers an enrolled fingerprint`() {
        fingerprint(hardware = true, enrolled = 1)
        assertTrue(availability().isUsable)
    }

    @Test
    fun `API 28 does not offer a sensor without an enrolled fingerprint`() {
        fingerprint(hardware = true, enrolled = 0)
        assertFalse(availability().isUsable)
    }

    @Test
    fun `API 28 does not offer a missing sensor`() {
        fingerprint(hardware = false, enrolled = 0)
        assertFalse(availability().isUsable)
    }

    @Test
    @Config(sdk = [29])
    fun `API 29 tells an enrolled fingerprint from a device credential`() {
        Shadow.extract<ShadowBiometricManager>(
            context.getSystemService(android.hardware.biometrics.BiometricManager::class.java),
        ).setCanAuthenticate(true)
        fingerprint(hardware = true, enrolled = 1)
        assertEquals(BiometricAvailability.Available(BiometricKind.FINGERPRINT), availability())
        fingerprint(hardware = true, enrolled = 0)
        assertEquals(BiometricAvailability.Available(BiometricKind.WEAK_CREDENTIAL), availability())
    }
}
