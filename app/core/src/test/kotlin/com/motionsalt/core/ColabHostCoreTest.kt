package com.motionsalt.core

import org.junit.Assert.*
import org.junit.Test

class ColabHostCoreTest {
    @Test
    fun detectorExtractsMsdPairingCard() {
        val p = Pairing("https://tunnel.trycloudflare.com", "tok_1234567890", "sess99")
        val code = Protocol.encode(p)
        val signals = ColabCardAndStatusDetector.parseObserverMessage("""{"type":"pairing","code":"$code"}""")
        assertEquals(1, signals.size)
        assertTrue(signals[0] is ColabPageSignal.PairingDetected)
        val extracted = ColabCardAndStatusDetector.extractPairingCode(code)
        assertEquals(p, extracted)
    }

    @Test
    fun allowListRestrictsUnknownHosts() {
        val allow = ColabHostAllowList()
        val colab = allow.evaluate("https://colab.research.google.com/drive/123", isMainFrame = true, hasUserGesture = false, mode = ColabAllowMode.COLAB)
        assertTrue(colab is NavDecision.Allow)
        val evil = allow.evaluate("https://evil.example.com/phish", isMainFrame = true, hasUserGesture = true, mode = ColabAllowMode.COLAB)
        assertTrue(evil is NavDecision.OpenExternal || evil is NavDecision.Block)
    }
}
