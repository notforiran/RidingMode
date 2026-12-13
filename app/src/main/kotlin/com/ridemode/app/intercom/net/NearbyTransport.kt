package com.ridemode.app.intercom.net

import android.content.Context
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.ridemode.app.intercom.core.LinkQuality
import java.io.InputStream

/**
 * The ONLY class in the codebase that imports `com.google.android.gms.nearby.*` (§2.1, §10).
 */
class NearbyTransport(context: Context) : IntercomTransport {

    companion object {
        const val SERVICE_ID = "com.ridemode.app.intercom.v1"
        private val STRATEGY = Strategy.P2P_POINT_TO_POINT
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context.applicationContext)

    @Volatile
    private var listener: TransportListener? = null

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    listener?.onBytesReceived(endpointId, bytes)
                }
                Payload.Type.STREAM -> {
                    val stream = payload.asStream()?.asInputStream() ?: return
                    listener?.onStreamReceived(endpointId, stream)
                }
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) = Unit
    }

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, connectionInfo: ConnectionInfo) {
            val authBind = connectionInfo.rawAuthenticationToken
                ?: connectionInfo.authenticationDigits.toByteArray(Charsets.UTF_8)
            listener?.onConnectionInitiated(
                endpointId = endpointId,
                authBind = authBind,
                isIncomingConnection = connectionInfo.isIncomingConnection,
                endpointInfo = connectionInfo.endpointInfo,
            )
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            listener?.onConnectionResult(endpointId, result.status.isSuccess)
        }

        override fun onDisconnected(endpointId: String) {
            listener?.onDisconnected(endpointId)
        }

        override fun onBandwidthChanged(endpointId: String, bandwidthInfo: BandwidthInfo) {
            val quality = when (bandwidthInfo.quality) {
                BandwidthInfo.Quality.HIGH -> LinkQuality.HIGH
                BandwidthInfo.Quality.MEDIUM -> LinkQuality.MEDIUM
                BandwidthInfo.Quality.LOW -> LinkQuality.LOW
                else -> LinkQuality.UNKNOWN
            }
            listener?.onBandwidthChanged(endpointId, quality)
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            listener?.onEndpointFound(endpointId, info.endpointInfo)
        }

        override fun onEndpointLost(endpointId: String) {
            listener?.onEndpointLost(endpointId)
        }
    }

    override fun setListener(listener: TransportListener?) {
        this.listener = listener
    }

    override fun startAdvertising(endpointInfo: ByteArray, onResult: (Boolean) -> Unit) {
        client.stopAdvertising()
        val options = AdvertisingOptions.Builder()
            .setStrategy(STRATEGY)
            .build()
        client.startAdvertising(endpointInfo, SERVICE_ID, connectionLifecycleCallback, options)
            .addOnSuccessListener { onResult(true) }
            .addOnFailureListener { err ->
                val alreadyActive = (err as? ApiException)?.statusCode == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING
                onResult(alreadyActive)
            }
    }

    override fun stopAdvertising() {
        client.stopAdvertising()
    }

    override fun startDiscovery(onResult: (Boolean) -> Unit) {
        client.stopDiscovery()
        val options = DiscoveryOptions.Builder()
            .setStrategy(STRATEGY)
            .build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
            .addOnSuccessListener { onResult(true) }
            .addOnFailureListener { err ->
                val alreadyActive = (err as? ApiException)?.statusCode == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING
                onResult(alreadyActive)
            }
    }

    override fun stopDiscovery() {
        client.stopDiscovery()
    }

    override fun requestConnection(
        localEndpointInfo: ByteArray,
        remoteEndpointId: String,
        onResult: (Boolean) -> Unit,
    ) {
        client.requestConnection(localEndpointInfo, remoteEndpointId, connectionLifecycleCallback)
            .addOnSuccessListener { onResult(true) }
            .addOnFailureListener { onResult(false) }
    }

    override fun acceptConnection(endpointId: String) {
        client.acceptConnection(endpointId, payloadCallback)
    }

    override fun rejectConnection(endpointId: String) {
        client.rejectConnection(endpointId)
    }

    override fun disconnectFromEndpoint(endpointId: String) {
        client.disconnectFromEndpoint(endpointId)
    }

    override fun stopAllEndpoints() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
    }

    override fun sendBytes(endpointId: String, bytes: ByteArray) {
        client.sendPayload(endpointId, Payload.fromBytes(bytes))
    }

    override fun sendStream(endpointId: String, stream: InputStream) {
        client.sendPayload(endpointId, Payload.fromStream(stream))
    }
}
