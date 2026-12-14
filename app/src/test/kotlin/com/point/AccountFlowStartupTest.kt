package com.point
import com.point.core.flow.AccountStore
import com.point.core.flow.BrowserOpener
import com.point.core.flow.DeviceKeyStore
import com.point.core.flow.InMemoryCircleStore
import com.point.core.flow.InMemoryPendingLogins
import com.point.core.flow.MemoryPointAiQuota
import com.point.core.flow.PointAccount
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class AccountFlowStartupTest {
    @Test
    fun coldShareDoesNotReadAccountOrKeyInlineAndCoalescesSync() = runTest {
        var accountReads = 0
        var keyReads = 0
        val store = object : AccountStore {
            override fun current(): PointAccount? {
                accountReads++
                return TEST_ACCOUNT
            }
            override suspend fun save(account: PointAccount) = Unit
            override suspend fun clear() = Unit
        }
        val client = FakeCircleClient()
        val keys = object : DeviceKeyStore {
            override fun keys() = TEST_KEYS.also { keyReads++ }
        }
        val flow = AccountFlow(
            parts = AccountParts(store, client, InMemoryCircleStore(), InMemoryPendingLogins(), keys, MemoryPointAiQuota()),
            browser = BrowserOpener {},
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            deviceName = { "test" },
            signInShown = { null },
            setSignIn = {},
            devicesShown = { null },
            setDevices = {},
            showDevices = {},
            onSignedIn = {},
            onCircleLearned = {},
            onForgotten = {},
        )
        flow.syncCircle()
        flow.syncCircle()
        assertEquals(0, accountReads)
        assertEquals(0, keyReads)
        assertNull(client.enrolledKey)
        advanceUntilIdle()
        assertEquals(1, keyReads)
        assertEquals(TEST_KEYS.publicKey, client.enrolledKey)
    }
}
