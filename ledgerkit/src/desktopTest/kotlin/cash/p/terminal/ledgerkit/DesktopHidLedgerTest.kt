package cash.p.terminal.ledgerkit

import cash.p.terminal.ledgerkit.apdu.LedgerException
import cash.p.terminal.ledgerkit.device.LedgerModel
import cash.p.terminal.ledgerkit.transport.DesktopHidPipe
import cash.p.terminal.ledgerkit.transport.HidDeviceHandle
import cash.p.terminal.ledgerkit.transport.HidExecutor
import cash.p.terminal.ledgerkit.transport.HostOs
import cash.p.terminal.ledgerkit.transport.LedgerHidFraming
import cash.p.terminal.ledgerkit.transport.LedgerHidOpenException
import cash.p.terminal.ledgerkit.transport.LedgerHidOpenException.Reason
import cash.p.terminal.ledgerkit.transport.NodeAccess
import cash.p.terminal.ledgerkit.transport.SingleThreadHidExecutor
import cash.p.terminal.ledgerkit.transport.classifyOpenFailure
import cash.p.terminal.ledgerkit.transport.isLedgerApduInterface
import cash.p.terminal.ledgerkit.transport.openFirstDevice
import cash.p.terminal.ledgerkit.transport.openSingleDevice
import cash.p.terminal.ledgerkit.transport.selectLedgerApduInterfaces
import kotlinx.coroutines.test.runTest
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopHidLedgerTest {
    @Test
    fun isLedgerApduInterface_signExtendedUsagePageWithoutInterfaceNumber_matches() {
        assertTrue(isLedgerApduInterface(vendorId = 0x2c97, usagePage = -96, interfaceNumber = -1))
    }

    @Test
    fun isLedgerApduInterface_unsignedUsagePage_matches() {
        assertTrue(isLedgerApduInterface(vendorId = 0x2c97, usagePage = 0xFFA0, interfaceNumber = -1))
    }

    @Test
    fun isLedgerApduInterface_linuxInterfaceZero_matches() {
        assertTrue(isLedgerApduInterface(vendorId = 0x2c97, usagePage = 0, interfaceNumber = 0))
    }

    @Test
    fun isLedgerApduInterface_fidoInterface_rejected() {
        assertFalse(isLedgerApduInterface(vendorId = 0x2c97, usagePage = 0xF1D0.toShort().toInt(), interfaceNumber = 1))
    }

    @Test
    fun isLedgerApduInterface_fidoInterfaceOnInterfaceZero_rejected() {
        assertFalse(isLedgerApduInterface(vendorId = 0x2c97, usagePage = 0xF1D0.toShort().toInt(), interfaceNumber = 0))
    }

    @Test
    fun isLedgerApduInterface_zeroUsagePageNonZeroInterface_rejected() {
        assertFalse(isLedgerApduInterface(vendorId = 0x2c97, usagePage = 0, interfaceNumber = 1))
    }

    @Test
    fun isLedgerApduInterface_otherVendor_rejected() {
        assertFalse(isLedgerApduInterface(vendorId = 0x1209, usagePage = -96, interfaceNumber = 0))
    }

    @Test
    fun selectLedgerApduInterfaces_filtersAndDeduplicatesByPath() {
        val first = FakeHidDevice(path = "/dev/hidraw0", productId = 0x5011)
        val duplicate = FakeHidDevice(path = "/dev/hidraw0", productId = 0x4011)
        val fido = FakeHidDevice(path = "/dev/hidraw1", usagePage = 0xF1D0.toShort().toInt(), interfaceNumber = 0)
        val otherVendor = FakeHidDevice(path = "/dev/hidraw2", vendorId = 0x1209)
        val second = FakeHidDevice(path = "/dev/hidraw3", usagePage = 0, interfaceNumber = 0, productId = 0x4011)

        val selected = selectLedgerApduInterfaces(listOf(first, duplicate, fido, otherVendor, second))

        assertEquals(listOf(first, second), selected)
    }

    @Test
    fun openSingleDevice_noValidDevices_throwsNotFound() {
        val fido = FakeHidDevice(path = "/dev/hidraw1", usagePage = 0xF1D0.toShort().toInt(), interfaceNumber = 0)
        val otherVendor = FakeHidDevice(path = "/dev/hidraw2", vendorId = 0x1209)

        val error = assertFailsWith<LedgerHidOpenException> {
            openSingleDevice(
                hidExecutor = InlineHidExecutor,
                enumerate = { listOf(fido, otherVendor) },
                os = HostOs.MacOs,
                nodeAccess = { NodeAccess(exists = true, canRead = true, canWrite = true) },
            )
        }

        assertEquals(Reason.NotFound, error.reason)
        assertEquals(0, fido.openCalls)
        assertEquals(0, otherVendor.openCalls)
    }

    @Test
    fun openSingleDevice_multipleValidDevices_throwsMultipleDevicesWithoutOpeningOrReenumerating() {
        val first = FakeHidDevice(path = "/dev/hidraw0")
        val second = FakeHidDevice(path = "/dev/hidraw1")
        var enumerations = 0

        assertFailsWith<LedgerException.MultipleDevices> {
            openSingleDevice(
                hidExecutor = InlineHidExecutor,
                enumerate = {
                    enumerations++
                    listOf(first, second)
                },
                os = HostOs.MacOs,
                nodeAccess = { NodeAccess(exists = true, canRead = true, canWrite = true) },
            )
        }

        assertEquals(1, enumerations)
        assertEquals(0, first.openCalls)
        assertEquals(0, second.openCalls)
    }

    @Test
    fun openSingleDevice_singleValidDevice_opensWithoutSecondEnumeration() {
        val device = FakeHidDevice(path = "/dev/hidraw0", productId = 0x5011)
        var enumerations = 0

        val opened = openSingleDevice(
            hidExecutor = InlineHidExecutor,
            enumerate = {
                enumerations++
                listOf(device)
            },
            os = HostOs.MacOs,
            nodeAccess = { NodeAccess(exists = true, canRead = true, canWrite = true) },
        )

        assertEquals(1, enumerations)
        assertEquals(1, device.openCalls)
        assertEquals("/dev/hidraw0", opened.device.path)
        assertEquals(0x5011, opened.device.productId)
        assertEquals(LedgerModel.NanoSPlus, opened.device.model)
    }

    @Test
    fun openSingleDevice_openFailsAndReenumerationFindsMultiple_throwsMultipleDevices() {
        val first = FakeHidDevice(path = "/dev/hidraw0", openResult = false)
        val second = FakeHidDevice(path = "/dev/hidraw1")
        var enumerations = 0

        assertFailsWith<LedgerException.MultipleDevices> {
            openSingleDevice(
                hidExecutor = InlineHidExecutor,
                enumerate = {
                    enumerations++
                    if (enumerations == 1) listOf(first) else listOf(first, second)
                },
                os = HostOs.MacOs,
                nodeAccess = { NodeAccess(exists = true, canRead = true, canWrite = true) },
            )
        }

        assertEquals(2, enumerations)
        assertEquals(1, first.openCalls)
        assertEquals(0, second.openCalls)
    }

    @Test
    fun openSingleDevice_openFailsStillEnumeratedOnLinuxWithoutPermission_throwsAccessDenied() {
        val device = FakeHidDevice(path = "/dev/hidraw0", openResult = false)

        val error = assertFailsWith<LedgerHidOpenException> {
            openSingleDevice(
                hidExecutor = InlineHidExecutor,
                enumerate = { listOf(device) },
                os = HostOs.Linux,
                nodeAccess = { NodeAccess(exists = true, canRead = false, canWrite = false) },
            )
        }

        assertEquals(Reason.AccessDenied, error.reason)
    }

    @Test
    fun classifyOpenFailure_coversAllOsAndPermissionCases() {
        assertEquals(Reason.NotFound, classifyOpenFailure(HostOs.Linux, stillEnumerated = false, fileExists = true, canRead = true, canWrite = true))
        assertEquals(Reason.NotFound, classifyOpenFailure(HostOs.Linux, stillEnumerated = true, fileExists = false, canRead = false, canWrite = false))
        assertEquals(Reason.AccessDenied, classifyOpenFailure(HostOs.Linux, stillEnumerated = true, fileExists = true, canRead = false, canWrite = true))
        assertEquals(Reason.AccessDenied, classifyOpenFailure(HostOs.Linux, stillEnumerated = true, fileExists = true, canRead = true, canWrite = false))
        assertEquals(Reason.Failed, classifyOpenFailure(HostOs.Linux, stillEnumerated = true, fileExists = true, canRead = true, canWrite = true))
        assertEquals(Reason.Busy, classifyOpenFailure(HostOs.MacOs, stillEnumerated = true, fileExists = false, canRead = false, canWrite = false))
        assertEquals(Reason.Busy, classifyOpenFailure(HostOs.Windows, stillEnumerated = true, fileExists = false, canRead = false, canWrite = false))
    }

    @Test
    fun desktopHidPipe_windowsFirstWriteAccessDenied_throwsBusy() {
        val device = FakeHidDevice(writeResults = mutableListOf(-1), lastErrorMessage = "WriteFile: (0x00000005) Access is denied.")
        val pipe = DesktopHidPipe(device, InlineHidExecutor, HostOs.Windows)

        val error = assertFailsWith<LedgerHidOpenException> { pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE)) }

        assertEquals(Reason.Busy, error.reason)
    }

    @Test
    fun desktopHidPipe_windowsWriteAccessDeniedAfterSuccessfulWrite_throwsTransportClosed() {
        val device = FakeHidDevice(writeResults = mutableListOf(64, -1), lastErrorMessage = "WriteFile: (0x00000005) Access is denied.")
        val pipe = DesktopHidPipe(device, InlineHidExecutor, HostOs.Windows)
        pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE))

        assertFailsWith<LedgerException.TransportClosed> { pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE)) }
    }

    @Test
    fun desktopHidPipe_nonWindowsFirstWriteAccessDenied_throwsTransportClosed() {
        val device = FakeHidDevice(writeResults = mutableListOf(-1), lastErrorMessage = "0x00000005")
        val pipe = DesktopHidPipe(device, InlineHidExecutor, HostOs.MacOs)

        assertFailsWith<LedgerException.TransportClosed> { pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE)) }
    }

    @Test
    fun openFirstDevice_windowsFirstWriteBusyDuringExchange_mapsToTransportClosed() = runTest {
        val device = FakeHidDevice(writeResults = mutableListOf(-1), lastErrorMessage = "0x00000005")
        val transport = openFirstDevice(
            hidExecutor = InlineHidExecutor,
            enumerate = { listOf(device) },
            os = HostOs.Windows,
            nodeAccess = { NodeAccess(exists = true, canRead = true, canWrite = true) },
        )

        val error = assertFailsWith<LedgerException.TransportClosed> {
            transport.exchange(byteArrayOf(0xB0.toByte(), 0x01, 0x00, 0x00, 0x00))
        }

        val cause = error.cause as LedgerHidOpenException
        assertEquals(Reason.Busy, cause.reason)
    }

    @Test
    fun desktopHidPipe_allCallsShareExecutorThreadAndCloseWaitsForInFlightRead() {
        // 4 submissions before close(): initial write + in-flight read + queued write + queued read.
        val queuedSubmissions = CountDownLatch(4)
        // 5th submission is pipe.close() after stale = true is published.
        val closeSubmitted = CountDownLatch(5)
        val executor = TestSingleThreadHidExecutor(
            onSubmit = {
                queuedSubmissions.countDown()
                closeSubmitted.countDown()
            },
        )
        try {
            val events = mutableListOf<String>()
            val threads = mutableSetOf<String>()
            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            val readFailure = AtomicReference<Throwable?>(null)
            val queuedWriteFailure = AtomicReference<Throwable?>(null)
            val queuedReadFailure = AtomicReference<Throwable?>(null)
            val closerFailure = AtomicReference<Throwable?>(null)
            val device = FakeHidDevice(
                onWrite = {
                    threads += Thread.currentThread().name
                    events += "write"
                },
                onRead = {
                    threads += Thread.currentThread().name
                    events += "read-start"
                    readEntered.countDown()
                    allowReadReturn.await(5, TimeUnit.SECONDS)
                    events += "read-end"
                    null
                },
                onClose = {
                    threads += Thread.currentThread().name
                    events += "close"
                },
            )
            val pipe = DesktopHidPipe(device, executor, HostOs.Windows)

            pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE))
            val reader = Thread {
                try {
                    pipe.read(500)
                } catch (error: Throwable) {
                    readFailure.set(error)
                }
            }.apply { start() }
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))

            // Queue write and read BEFORE close() so both enter the executor and observe stale inside it.
            val queuedWriter = Thread {
                try {
                    assertFailsWith<LedgerException.TransportClosed> {
                        pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE))
                    }
                } catch (error: Throwable) {
                    queuedWriteFailure.set(error)
                }
            }.apply { start() }
            val queuedReader = Thread {
                try {
                    assertFailsWith<LedgerException.TransportClosed> {
                        pipe.read(500)
                    }
                } catch (error: Throwable) {
                    queuedReadFailure.set(error)
                }
            }.apply { start() }
            assertTrue(queuedSubmissions.await(5, TimeUnit.SECONDS))

            val closer = Thread {
                try {
                    pipe.close()
                } catch (error: Throwable) {
                    closerFailure.set(error)
                }
            }.apply { start() }
            assertTrue(closeSubmitted.await(5, TimeUnit.SECONDS))

            allowReadReturn.countDown()
            reader.join(5000)
            queuedWriter.join(5000)
            queuedReader.join(5000)
            closer.join(5000)
            assertFalse(reader.isAlive)
            assertFalse(queuedWriter.isAlive)
            assertFalse(queuedReader.isAlive)
            assertFalse(closer.isAlive)
            pipe.close()

            queuedWriteFailure.get()?.let { throw it }
            queuedReadFailure.get()?.let { throw it }
            closerFailure.get()?.let { throw it }
            assertTrue(readFailure.get() is LedgerException.TransportClosed)
            assertEquals(listOf("write", "read-start", "read-end", "close"), events)
            assertEquals(setOf("test-hid"), threads)
            assertEquals(1, device.closeCalls)
            assertEquals(1, device.writeCalls)
            assertEquals(1, device.readCalls)
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun desktopHidPipe_closeWaitsForInFlightWriteAndInvalidatesResult() {
        // 2 submissions: in-flight write + pipe.close() after stale = true is published.
        val closeSubmitted = CountDownLatch(2)
        val executor = TestSingleThreadHidExecutor(onSubmit = { closeSubmitted.countDown() })
        try {
            val events = mutableListOf<String>()
            val threads = mutableSetOf<String>()
            val writeEntered = CountDownLatch(1)
            val allowWriteReturn = CountDownLatch(1)
            val writeFailure = AtomicReference<Throwable?>(null)
            val closerFailure = AtomicReference<Throwable?>(null)
            val device = FakeHidDevice(
                onWrite = {
                    threads += Thread.currentThread().name
                    events += "write-start"
                    writeEntered.countDown()
                    allowWriteReturn.await(5, TimeUnit.SECONDS)
                    events += "write-end"
                },
                onClose = {
                    threads += Thread.currentThread().name
                    events += "close"
                },
            )
            val pipe = DesktopHidPipe(device, executor, HostOs.MacOs)

            val writer = Thread {
                try {
                    pipe.write(ByteArray(LedgerHidFraming.PACKET_SIZE))
                } catch (error: Throwable) {
                    writeFailure.set(error)
                }
            }.apply { start() }
            assertTrue(writeEntered.await(5, TimeUnit.SECONDS))

            val closer = Thread {
                try {
                    pipe.close()
                } catch (error: Throwable) {
                    closerFailure.set(error)
                }
            }.apply { start() }
            assertTrue(closeSubmitted.await(5, TimeUnit.SECONDS))

            allowWriteReturn.countDown()
            writer.join(5000)
            closer.join(5000)
            assertFalse(writer.isAlive)
            assertFalse(closer.isAlive)

            closerFailure.get()?.let { throw it }
            assertTrue(writeFailure.get() is LedgerException.TransportClosed)
            assertEquals(listOf("write-start", "write-end", "close"), events)
            assertEquals(setOf("test-hid"), threads)
            assertEquals(1, device.closeCalls)
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun desktopHidPipe_readReturnsNullOnTimeout() {
        val device = FakeHidDevice(onRead = { null })
        val pipe = DesktopHidPipe(device, InlineHidExecutor, HostOs.Linux)

        assertNull(pipe.read(100))
    }

    @Test
    fun singleThreadHidExecutor_interruptedWhileOpenInFlight_closesOrphanedTransportOnExecutor() {
        val executor = SingleThreadHidExecutor()
        try {
            val openEntered = CountDownLatch(1)
            val allowOpenReturn = CountDownLatch(1)
            val closedOnExecutor = CountDownLatch(1)
            var closeThreadName: String? = null
            val device = object : HidDeviceHandle {
                override val path = "/dev/hidraw0"
                override val vendorId = LedgerModel.VENDOR_ID
                override val productId = 0x5011
                override val usagePage = 0xFFA0
                override val interfaceNumber = -1
                override val lastErrorMessage: String? = null

                override fun open(): Boolean {
                    openEntered.countDown()
                    allowOpenReturn.await(5, TimeUnit.SECONDS)
                    return true
                }

                override fun write(packet: ByteArray): Int = packet.size
                override fun read(timeoutMillis: Int): ByteArray? = null
                override fun close() {
                    closeThreadName = Thread.currentThread().name
                    closedOnExecutor.countDown()
                }
            }
            val callerFailure = AtomicReference<Throwable?>(null)
            val caller = Thread {
                try {
                    openSingleDevice(executor, { listOf(device) }, HostOs.MacOs) { NodeAccess(true, true, true) }
                } catch (error: Throwable) {
                    callerFailure.set(error)
                }
            }.apply { start() }
            assertTrue(openEntered.await(5, TimeUnit.SECONDS))

            caller.interrupt()
            caller.join(5000)
            assertFalse(caller.isAlive)
            assertTrue(callerFailure.get() is InterruptedException)

            allowOpenReturn.countDown()
            assertTrue(closedOnExecutor.await(5, TimeUnit.SECONDS))
            assertEquals("ledger-hid", closeThreadName)
        } finally {
            executor.shutdown()
        }
    }

    @Test
    fun desktopHidPipe_interruptedCloseCaller_stillClosesHandleOnExecutor() {
        val executor = SingleThreadHidExecutor()
        try {
            val readEntered = CountDownLatch(1)
            val allowReadReturn = CountDownLatch(1)
            val closedOnExecutor = CountDownLatch(1)
            var closeThreadName: String? = null
            val device = FakeHidDevice(
                onRead = {
                    readEntered.countDown()
                    allowReadReturn.await(5, TimeUnit.SECONDS)
                    null
                },
                onClose = {
                    closeThreadName = Thread.currentThread().name
                    closedOnExecutor.countDown()
                },
            )
            val pipe = DesktopHidPipe(device, executor, HostOs.MacOs)
            val reader = Thread { runCatching { pipe.read(500) } }.apply { start() }
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))

            val closer = Thread { pipe.close() }.apply { start() }
            // Wait until closer enters future.get(), then interrupt it before read returns.
            while (closer.state != Thread.State.WAITING) {
                Thread.yield()
            }
            closer.interrupt()
            closer.join(5000)
            assertFalse(closer.isAlive)

            allowReadReturn.countDown()
            reader.join(5000)
            assertTrue(closedOnExecutor.await(5, TimeUnit.SECONDS))
            assertEquals("ledger-hid", closeThreadName)
            assertEquals(1, device.closeCalls)
        } finally {
            executor.shutdown()
        }
    }

    private object InlineHidExecutor : HidExecutor {
        override fun <T> run(block: () -> T): T = block()
    }

    private class TestSingleThreadHidExecutor(
        private val onSubmit: () -> Unit = {},
    ) : HidExecutor {
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-hid").apply { isDaemon = true }
        }

        override fun <T> run(block: () -> T): T = try {
            val future = executor.submit(Callable(block))
            onSubmit()
            future.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }

        fun shutdown() {
            executor.shutdownNow()
        }
    }

    private class FakeHidDevice(
        override val path: String = "/dev/hidraw0",
        override val vendorId: Int = LedgerModel.VENDOR_ID,
        override val productId: Int = 0x5011,
        override val usagePage: Int = 0xFFA0,
        override val interfaceNumber: Int = -1,
        override val lastErrorMessage: String? = null,
        private val openResult: Boolean = true,
        private val writeResults: MutableList<Int> = mutableListOf(),
        private val onWrite: () -> Unit = {},
        private val onRead: () -> ByteArray? = { null },
        private val onClose: () -> Unit = {},
    ) : HidDeviceHandle {
        var openCalls = 0
        var writeCalls = 0
        var readCalls = 0
        var closeCalls = 0

        override fun open(): Boolean {
            openCalls++
            return openResult
        }

        override fun write(packet: ByteArray): Int {
            writeCalls++
            onWrite()
            return if (writeResults.isNotEmpty()) writeResults.removeAt(0) else packet.size
        }

        override fun read(timeoutMillis: Int): ByteArray? {
            readCalls++
            return onRead()
        }

        override fun close() {
            closeCalls++
            onClose()
        }
    }
}
