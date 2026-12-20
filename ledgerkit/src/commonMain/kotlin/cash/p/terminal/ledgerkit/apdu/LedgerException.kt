package cash.p.terminal.ledgerkit.apdu

public sealed class LedgerException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    public class UserRejected : LedgerException("Rejected on the device")
    public class AppNotInstalled : LedgerException("App is not installed on the device")
    public class DeviceLocked : LedgerException("Device is locked")
    public class DeviceNotOnboarded : LedgerException("Device is not set up yet")
    public class WrongAppOpen : LedgerException("Another app is open on the device")
    public class DataTooLarge : LedgerException("Data is too large for the device")

    /** App resources exhausted for this session; reopening the app restores them. */
    public class KeyDerivationLimit : LedgerException("The device app ran out of resources for this session; reopen the app")

    /** Raised by app clients for their own status word. */
    public class BlindSigningRequired : LedgerException("Blind signing is disabled in the device app")

    public class AppVersionTooOld(
        public val appName: String,
        public val actual: String,
        public val required: String,
    ) : LedgerException("$appName $actual is older than $required")

    /** The app refused the request as malformed or unsupported; raised by app clients for their own status words. */
    public class InvalidRequest(public val statusWord: Int) :
        LedgerException("The app refused the request: 0x${statusWord.toString(16).padStart(4, '0')}")

    /** The app finished the request but answered with data that breaks the protocol; nothing of it is used. */
    public class MalformedResponse(detail: String) : LedgerException("Malformed answer from the device: $detail")

    public class TransportClosed(cause: Throwable? = null) : LedgerException("Connection to the device is closed", cause)

    public class MultipleDevices : LedgerException("Multiple Ledger devices are connected")

    public class Unknown(public val statusWord: Int) :
        LedgerException("Unexpected status word 0x${statusWord.toString(16).padStart(4, '0')}")

    public companion object {
        public fun fromStatusWord(statusWord: Int): LedgerException = when (statusWord) {
            StatusWord.USER_REJECTED -> UserRejected()
            StatusWord.APP_NOT_INSTALLED -> AppNotInstalled()
            StatusWord.DEVICE_LOCKED, StatusWord.SECURITY_STATUS_NOT_SATISFIED -> DeviceLocked()
            StatusWord.CLA_NOT_SUPPORTED, StatusWord.INS_NOT_SUPPORTED, StatusWord.APP_NOT_OPEN -> WrongAppOpen()
            StatusWord.DATA_TOO_LARGE -> DataTooLarge()
            in StatusWord.DEVICE_NOT_ONBOARDED -> DeviceNotOnboarded()
            else -> Unknown(statusWord)
        }
    }
}
