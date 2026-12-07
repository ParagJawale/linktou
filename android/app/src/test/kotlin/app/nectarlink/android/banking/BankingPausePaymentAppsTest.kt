// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.banking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BankingPausePaymentAppsTest {
    private val gpay = "com.google.android.apps.nbu.paisa.user"
    private val cred = "com.dreamplug.androidapp"
    private val phonepe = "com.phonepe.app"
    private val bank = "com.example.bank"

    @Test
    fun `installed payment apps are added and chosen ones stay`() {
        val chosen = setOf(bank, gpay)
        val installed = setOf(gpay, cred, phonepe, "com.whatsapp")
        assertEquals(
            setOf(bank, gpay, cred, phonepe),
            BankingPause.mergePaymentApps(chosen, installed),
        )
    }

    @Test
    fun `payment apps that are not installed are not added`() {
        assertEquals(emptySet<String>(), BankingPause.mergePaymentApps(emptySet(), setOf(bank)))
        assertEquals(setOf(bank), BankingPause.mergePaymentApps(setOf(bank), setOf(bank)))
    }

    @Test
    fun `suggested apps are the installed payment apps not chosen yet`() {
        assertEquals(
            setOf(cred),
            BankingPause.suggestedPaymentApps(setOf(gpay), setOf(gpay, cred, bank)),
        )
        assertTrue(
            BankingPause.suggestedPaymentApps(setOf(gpay, cred), setOf(gpay, cred)).isEmpty(),
        )
    }

    @Test
    fun `the defaults cover the payment apps Pollar uses`() {
        assertTrue(gpay in BankingPause.DEFAULT_PAYMENT_APPS)
        assertTrue(cred in BankingPause.DEFAULT_PAYMENT_APPS)
    }
}
