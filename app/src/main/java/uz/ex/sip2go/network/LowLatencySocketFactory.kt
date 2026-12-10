package uz.ex.sip2go.network

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * Plain TCP sockets tuned for voice over the WebSocket (TLS is layered on
 * top by OkHttp, so the traffic still looks like ordinary HTTPS).
 *
 * - TCP_NODELAY: audio frames are ~50 bytes every 20 ms; Nagle would hold
 *   them back waiting for ACKs.
 * - TCP_NOTSENT_LOWAT: limits how much *unsent* data the kernel accepts, so
 *   during a network stall stale audio stays in OkHttp's queue (where
 *   DeviceWebSocket.sendAudio drops it) instead of in a multi-megabyte kernel
 *   buffer. Unlike a small SO_SNDBUF it does not limit in-flight data, so
 *   high-RTT mobile links keep full throughput.
 */
class LowLatencySocketFactory : SocketFactory() {

    override fun createSocket(): Socket = TunedSocket()

    override fun createSocket(host: String?, port: Int): Socket =
        TunedSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        TunedSocket().apply {
            bind(java.net.InetSocketAddress(localHost, localPort))
            connect(java.net.InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        TunedSocket().apply { connect(java.net.InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        TunedSocket().apply {
            bind(java.net.InetSocketAddress(localAddress, localPort))
            connect(java.net.InetSocketAddress(address, port))
        }

    private class TunedSocket : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            super.connect(endpoint, timeout)
            tune(this)
        }
    }

    companion object {
        private const val TAG = "LowLatencySocket"

        // Linux value; not exposed in OsConstants.
        private const val TCP_NOTSENT_LOWAT = 25
        private const val NOTSENT_LOWAT_BYTES = 4096

        private fun tune(socket: Socket) {
            try {
                socket.tcpNoDelay = true
            } catch (e: Exception) {
                Log.w(TAG, "TCP_NODELAY not applied", e)
            }
            try {
                // fromSocket() dups the descriptor; options apply to the same socket.
                ParcelFileDescriptor.fromSocket(socket).use { pfd ->
                    Os.setsockoptInt(
                        pfd.fileDescriptor,
                        OsConstants.IPPROTO_TCP,
                        TCP_NOTSENT_LOWAT,
                        NOTSENT_LOWAT_BYTES,
                    )
                }
            } catch (e: Exception) {
                // Old kernel or restricted: harmless, we just lose the cap.
                Log.i(TAG, "TCP_NOTSENT_LOWAT not applied: ${e.message}")
            }
        }
    }
}
