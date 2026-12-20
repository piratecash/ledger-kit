package cash.p.terminal.ledgerkit.transport

import cash.p.terminal.ledgerkit.apdu.LedgerException
import cash.p.terminal.ledgerkit.device.LedgerModel
import org.hid4java.HidDevice
import org.hid4java.HidManager
import org.hid4java.HidServices
import org.hid4java.HidServicesSpecification
import org.hid4java.ScanMode
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile

public data class DesktopLedgerDevice(
    public val path: String,
    public val productId: Int,
    public val model: LedgerModel,
)

public class DesktopOpenedLedger(
    public val device: DesktopLedgerDevice,
    public val transport: LedgerTransport,
)

public class LedgerHidOpenException(
    public val reason: Reason,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    public enum class Reason { NotFound, AccessDenied, Busy, Failed }
}

public object DesktopHidLedger {
    private val hidExecutor: HidExecutor = SingleThreadHidExecutor()

    // Created on hidExecutor so HidApi.init and all hidapi calls share one thread.
    private var hidServicesInstance: HidServices? = null

    private fun hidServices(): HidServices = hidServicesInstance ?: HidManager.getHidServices(
        HidServicesSpecification().apply {
            isAutoStart = false
            scanMode = ScanMode.NO_SCAN
            isAutoShutdown = false
        }
    ).also { hidServicesInstance = it }

    public fun attachedDevices(): List<DesktopLedgerDevice> = hidExecutor.run {
        selectLedgerApduInterfaces(enumerateDevices()).map { it.toLedgerDevice() }
    }

    public fun openSingle(): DesktopOpenedLedger = openSingleDevice(
        hidExecutor = hidExecutor,
        enumerate = ::enumerateDevices,
        os = HostOs.current,
        nodeAccess = ::inspectNodeAccess,
    )

    /** Opens the first connected Ledger. */
    public fun openFirst(): LedgerTransport = openFirstDevice(
        hidExecutor = hidExecutor,
        enumerate = ::enumerateDevices,
        os = HostOs.current,
        nodeAccess = ::inspectNodeAccess,
    )

    private fun enumerateDevices(): List<HidDeviceHandle> =
        hidServices().attachedHidDevices.map(::RealHidDeviceHandle)
}

internal enum class HostOs {
    Linux,
    MacOs,
    Windows,
    ;

    companion object {
        val current: HostOs by lazy {
            val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            when {
                osName.contains("win") -> Windows
                osName.contains("mac") -> MacOs
                else -> Linux
            }
        }
    }
}

internal interface HidExecutor {
    fun <T> run(block: () -> T): T
    fun <T> run(onInterrupt: (T) -> Unit, block: () -> T): T = run(block)
    fun runMandatory(block: () -> Unit): Unit = run(block)
}

internal interface HidDeviceHandle {
    val path: String
    val vendorId: Int
    val productId: Int
    val usagePage: Int
    val interfaceNumber: Int
    val lastErrorMessage: String?

    fun open(): Boolean
    fun write(packet: ByteArray): Int
    fun read(timeoutMillis: Int): ByteArray?
    fun close()
}

internal data class NodeAccess(
    val exists: Boolean,
    val canRead: Boolean,
    val canWrite: Boolean,
)

// macOS and Windows expose the APDU interface by usage page; Linux hidraw reports usage page 0 on interface 0.
private const val APDU_USAGE_PAGE = 0xFFA0
private const val APDU_INTERFACE_NUMBER = 0

/** hid4java hands over hidapi's unsigned shorts sign-extended, so 0xFFA0 arrives as -96. */
internal fun isLedgerApduInterface(vendorId: Int, usagePage: Int, interfaceNumber: Int): Boolean {
    if ((vendorId and 0xFFFF) != LedgerModel.VENDOR_ID) return false
    val unsignedUsagePage = usagePage and 0xFFFF
    return unsignedUsagePage == APDU_USAGE_PAGE || (unsignedUsagePage == 0 && interfaceNumber == APDU_INTERFACE_NUMBER)
}

internal fun selectLedgerApduInterfaces(devices: List<HidDeviceHandle>): List<HidDeviceHandle> =
    devices
        .filter { isLedgerApduInterface(it.vendorId, it.usagePage, it.interfaceNumber) }
        .distinctBy { it.path }

internal fun classifyOpenFailure(
    os: HostOs,
    stillEnumerated: Boolean,
    fileExists: Boolean,
    canRead: Boolean,
    canWrite: Boolean,
): LedgerHidOpenException.Reason {
    if (!stillEnumerated) return LedgerHidOpenException.Reason.NotFound
    return when (os) {
        HostOs.Linux -> when {
            !fileExists -> LedgerHidOpenException.Reason.NotFound
            !canRead || !canWrite -> LedgerHidOpenException.Reason.AccessDenied
            else -> LedgerHidOpenException.Reason.Failed
        }
        HostOs.MacOs, HostOs.Windows -> LedgerHidOpenException.Reason.Busy
    }
}

internal fun openSingleDevice(
    hidExecutor: HidExecutor,
    enumerate: () -> List<HidDeviceHandle>,
    os: HostOs,
    nodeAccess: (String) -> NodeAccess,
): DesktopOpenedLedger = hidExecutor.run(onInterrupt = { it.transport.close() }) {
    val candidates = selectLedgerApduInterfaces(enumerate())
    when {
        candidates.isEmpty() -> throw LedgerHidOpenException(
            LedgerHidOpenException.Reason.NotFound,
            "No Ledger device connected",
        )
        candidates.size > 1 -> throw LedgerException.MultipleDevices()
        else -> {
            val handle = candidates.single()
            val transport = openValidatedDevice(handle, hidExecutor, enumerate, failOnMultiple = true, os, nodeAccess)
            DesktopOpenedLedger(device = handle.toLedgerDevice(), transport = transport)
        }
    }
}

internal fun openFirstDevice(
    hidExecutor: HidExecutor,
    enumerate: () -> List<HidDeviceHandle>,
    os: HostOs,
    nodeAccess: (String) -> NodeAccess,
): LedgerTransport = hidExecutor.run(onInterrupt = { it.close() }) {
    val handle = selectLedgerApduInterfaces(enumerate()).firstOrNull()
        ?: throw LedgerException.TransportClosed()
    val transport = try {
        openValidatedDevice(handle, hidExecutor, enumerate, failOnMultiple = false, os, nodeAccess)
    } catch (error: LedgerHidOpenException) {
        throw LedgerException.TransportClosed(error)
    }
    TransportClosedMappingTransport(transport)
}

private fun openValidatedDevice(
    device: HidDeviceHandle,
    hidExecutor: HidExecutor,
    enumerate: () -> List<HidDeviceHandle>,
    failOnMultiple: Boolean,
    os: HostOs,
    nodeAccess: (String) -> NodeAccess,
): LedgerTransport {
    if (device.open()) return HidLedgerTransport(DesktopHidPipe(device, hidExecutor, os))
    val remaining = selectLedgerApduInterfaces(enumerate())
    if (failOnMultiple && remaining.size > 1) throw LedgerException.MultipleDevices()
    val stillEnumerated = remaining.any { it.path == device.path }
    val access = if (os == HostOs.Linux && stillEnumerated) nodeAccess(device.path) else NodeAccess(false, false, false)
    val reason = classifyOpenFailure(
        os = os,
        stillEnumerated = stillEnumerated,
        fileExists = access.exists,
        canRead = access.canRead,
        canWrite = access.canWrite,
    )
    throw LedgerHidOpenException(reason, "Failed to open Ledger device at ${device.path}: $reason")
}

private fun HidDeviceHandle.toLedgerDevice(): DesktopLedgerDevice {
    val pid = productId and 0xFFFF
    return DesktopLedgerDevice(path = path, productId = pid, model = LedgerModel.fromProductId(pid))
}

private fun inspectNodeAccess(path: String): NodeAccess = try {
    val node = Path.of(path)
    if (!Files.exists(node)) {
        NodeAccess(exists = false, canRead = false, canWrite = false)
    } else {
        NodeAccess(exists = true, canRead = Files.isReadable(node), canWrite = Files.isWritable(node))
    }
} catch (_: InvalidPathException) {
    NodeAccess(exists = false, canRead = false, canWrite = false)
}

internal class SingleThreadHidExecutor : HidExecutor {
    @Volatile
    private var workerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ledger-hid").apply {
            isDaemon = true
            workerThread = this
        }
    }

    override fun <T> run(block: () -> T): T = run(onInterrupt = {}, block = block)

    override fun <T> run(onInterrupt: (T) -> Unit, block: () -> T): T {
        if (Thread.currentThread() === workerThread) return block()
        val abandoned = AtomicBoolean(false)
        val future = executor.submit(
            Callable {
                if (abandoned.get()) throw AbandonedTaskException
                val result = block()
                if (abandoned.get()) {
                    onInterrupt(result)
                    throw AbandonedTaskException
                }
                result
            },
        )
        return try {
            future.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            abandoned.set(true)
            // Covers the narrow window where block() already returned before abandoned became visible.
            executor.execute {
                try {
                    onInterrupt(future.get())
                } catch (_: Throwable) {
                }
            }
            throw error
        }
    }

    private object AbandonedTaskException : Exception()

    override fun runMandatory(block: () -> Unit) {
        if (Thread.currentThread() === workerThread) {
            block()
            return
        }
        val future = executor.submit(block)
        try {
            future.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            // Keep the queued cleanup running on workerThread even when the caller stops waiting.
        }
    }

    internal fun shutdown() {
        executor.shutdownNow()
    }
}

private class RealHidDeviceHandle(private val device: HidDevice) : HidDeviceHandle {
    override val path: String get() = device.path
    override val vendorId: Int get() = device.vendorId
    override val productId: Int get() = device.productId
    override val usagePage: Int get() = device.usagePage
    override val interfaceNumber: Int get() = device.interfaceNumber
    override val lastErrorMessage: String? get() = device.lastErrorMessage

    override fun open(): Boolean = device.open()

    override fun write(packet: ByteArray): Int = device.write(packet, packet.size, REPORT_ID)

    override fun read(timeoutMillis: Int): ByteArray? {
        val buffer = ByteArray(LedgerHidFraming.PACKET_SIZE)
        val read = device.read(buffer, timeoutMillis)
        if (read < 0) throw LedgerException.TransportClosed()
        return if (read == 0) null else buffer.copyOf(read)
    }

    override fun close() {
        device.close()
    }

    private companion object {
        const val REPORT_ID: Byte = 0
    }
}

private class TransportClosedMappingTransport(private val inner: LedgerTransport) : LedgerTransport {
    override suspend fun exchange(apdu: ByteArray): ByteArray = try {
        inner.exchange(apdu)
    } catch (error: LedgerHidOpenException) {
        throw LedgerException.TransportClosed(error)
    }

    override fun close() {
        inner.close()
    }
}

internal class DesktopHidPipe(
    private val handle: HidDeviceHandle,
    private val hidExecutor: HidExecutor,
    private val os: HostOs,
) : HidPacketPipe {
    @Volatile
    private var stale = false

    // Executor-confined: accessed only inside hidExecutor.run.
    private var closed = false
    private var hasCompletedWrite = false

    override fun write(packet: ByteArray) {
        if (stale) throw LedgerException.TransportClosed()
        hidExecutor.run {
            if (stale || closed) throw LedgerException.TransportClosed()
            val written = handle.write(packet)
            if (stale) throw LedgerException.TransportClosed()
            if (written < 0) {
                if (os == HostOs.Windows && !hasCompletedWrite && handle.lastErrorMessage?.contains(WINDOWS_ACCESS_DENIED) == true) {
                    throw LedgerHidOpenException(
                        LedgerHidOpenException.Reason.Busy,
                        "Ledger is claimed by another application",
                    )
                }
                throw LedgerException.TransportClosed()
            }
            hasCompletedWrite = true
        }
    }

    override fun read(timeoutMillis: Int): ByteArray? {
        if (stale) throw LedgerException.TransportClosed()
        return hidExecutor.run {
            if (stale || closed) throw LedgerException.TransportClosed()
            val bytes = handle.read(timeoutMillis)
            if (stale) throw LedgerException.TransportClosed()
            bytes
        }
    }

    override fun close() {
        stale = true
        hidExecutor.runMandatory {
            if (!closed) {
                closed = true
                handle.close()
            }
        }
    }

    private companion object {
        const val WINDOWS_ACCESS_DENIED = "0x00000005"
    }
}
