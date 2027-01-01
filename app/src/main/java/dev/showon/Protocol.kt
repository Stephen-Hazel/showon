package dev.showon

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings
import java.net.Inet4Address

/**
 * Wire format (sender -> receiver, over one TCP connection):
 *   int  MAGIC
 *   then a sequence of packets:
 *     byte TYPE_CONFIG, int width, int height, int len, byte[len] codec config (SPS/PPS)
 *     byte TYPE_FRAME,  long ptsUs, byte keyFrame, int len, byte[len] H.264 access unit
 */
object Protocol {
    const val PORT = 47800
    const val SERVICE_TYPE = "_scrmirror._tcp."
    const val MAGIC = 0x534D5231 // "SMR1"
    const val TYPE_CONFIG = 1
    const val TYPE_FRAME = 2
    const val MAX_FRAME_BYTES = 32 * 1024 * 1024
}

object Net {
    fun localIpv4(context: Context): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses
            .map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }

    fun deviceName(context: Context): String {
        val name = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) {
            null
        }
        return if (name.isNullOrBlank()) Build.MODEL else name
    }
}
