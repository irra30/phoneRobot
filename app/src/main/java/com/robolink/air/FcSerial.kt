package com.robolink.air

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager

/** USB serial link to the flight controller (Pixhawk USB = CDC-ACM, or a USB-UART adapter on TELEM). */
class FcSerial(
    private val ctx: Context,
    private val baud: Int,
    private val onData: (ByteArray) -> Unit,
    private val onStatus: (connected: Boolean, text: String) -> Unit,
) : SerialInputOutputManager.Listener {

    private val usb = ctx.getSystemService(UsbManager::class.java)
    private var port: UsbSerialPort? = null
    private var io: SerialInputOutputManager? = null
    @Volatile var connected = false; private set
    @Volatile private var permissionPending = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            permissionPending = false
            tryConnect()
        }
    }

    init {
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun findDriver(): UsbSerialDriver? {
        UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()?.let { return it }
        // Unknown VID/PID but a CDC-ACM interface (most Pixhawk-style boards)
        for (d in usb.deviceList.values) {
            for (i in 0 until d.interfaceCount) {
                if (d.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_COMM) return CdcAcmSerialDriver(d)
            }
        }
        return null
    }

    @Synchronized
    fun tryConnect() {
        if (connected || permissionPending) return
        val drv = findDriver() ?: run { onStatus(false, "בקר לא מחובר ל-USB"); return }
        val dev = drv.device
        if (!usb.hasPermission(dev)) {
            permissionPending = true
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ACTION).setPackage(ctx.packageName), flags)
            usb.requestPermission(dev, pi)
            onStatus(false, "ממתין לאישור USB במסך")
            return
        }
        try {
            val conn = usb.openDevice(dev) ?: run { onStatus(false, "פתיחת USB נכשלה"); return }
            val p = drv.ports[0]
            p.open(conn)
            p.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            try { p.dtr = true; p.rts = true } catch (_: Exception) {}
            port = p
            io = SerialInputOutputManager(p, this).also { it.start() }
            connected = true
            val name = dev.productName ?: "USB %04X:%04X".format(dev.vendorId, dev.productId)
            onStatus(true, name)
        } catch (e: Exception) {
            close()
            onStatus(false, "שגיאת USB: ${e.message}")
        }
    }

    // Called from the UDP thread (ground MAVLink) and the camera thread (LANDING_TARGET): one frame at a time.
    @Synchronized
    fun write(data: ByteArray) {
        val p = port ?: return
        try { p.write(data, 200) } catch (e: Exception) { disconnect("נכשלה כתיבה לבקר") }
    }

    override fun onNewData(data: ByteArray) = onData(data)

    override fun onRunError(e: Exception) = disconnect("הבקר נותק")

    private fun disconnect(reason: String) {
        close()
        onStatus(false, reason)
    }

    @Synchronized
    fun close() {
        connected = false
        try { io?.stop() } catch (_: Exception) {}
        try { port?.close() } catch (_: Exception) {}
        io = null; port = null
    }

    fun release() {
        close()
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    companion object {
        private const val ACTION = "com.robolink.USB_PERMISSION"
    }
}
