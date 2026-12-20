package com.ridemode.app.intercom.net

import android.content.Context
import android.os.Handler
import android.os.Looper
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The ONLY class in the codebase that imports `com.google.android.gms.nearby.*` (§2.1, §10).
 */
class NearbyTransport(context: Context) : IntercomTransport {

    companion object {
        const val SERVICE_ID = "com.ridemode.app.intercom.v1"
        private val STRATEGY = Strategy.P2P_POINT_TO_POINT
        private const val RETRY_DELAY_MS = 200L
    }

    private val client: ConnectionsClient = Nearby.getConnectionsClient(context.applicationContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val advGeneration = AtomicInteger(0)
    private val discGeneration = AtomicInteger(0)
    private val activeTxStreamPayloads = ConcurrentHashMap<String, Long>()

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

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val txId = activeTxStreamPayloads[endpointId] ?: return
            if (update.payloadId == txId &&
                (update.status == PayloadTransferUpdate.Status.FAILURE ||
                    update.status == PayloadTransferUpdate.Status.CANCELED)
            ) {
                activeTxStreamPayloads.remove(endpointId, txId)
                listener?.onTxStreamFailed(endpointId)
            }
        }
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
            val code = result.status.statusCode.coerceAtLeast(0)
            listener?.onConnectionResultWithCode(endpointId, result.status.isSuccess, code)
        }

        override fun onDisconnected(endpointId: String) {
            activeTxStreamPayloads.remove(endpointId)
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
        val gen = advGeneration.incrementAndGet()
        val infoCopy = endpointInfo.copyOf()
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val launch = {
            if (started.compareAndSet(false, true) && advGeneration.get() == gen) {
                attemptStartAdvertising(infoCopy, gen, retriesLeft = 2, onResult = onResult)
            }
        }
        client.stopAdvertising()
        mainHandler.postDelayed({ launch() }, 100L)
    }

    private fun attemptStartAdvertising(
        endpointInfo: ByteArray,
        gen: Int,
        retriesLeft: Int,
        onResult: (Boolean) -> Unit,
    ) {
        if (advGeneration.get() != gen) return
        val options = AdvertisingOptions.Builder()
            .setStrategy(STRATEGY)
            .build()
        client.startAdvertising(endpointInfo, SERVICE_ID, connectionLifecycleCallback, options)
            .addOnSuccessListener {
                if (advGeneration.get() == gen) {
                    listener?.onAdvertisingResult(true, 0)
                    onResult(true)
                }
            }
            .addOnFailureListener { err ->
                if (advGeneration.get() != gen) return@addOnFailureListener
                val rawCode = (err as? ApiException)?.statusCode
                val diagCode = rawCode?.coerceAtLeast(0) ?: 999
                val shouldRetry = retriesLeft > 0 && (
                    rawCode == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING ||
                        rawCode == ConnectionsStatusCodes.STATUS_OUT_OF_ORDER_API_CALL ||
                        rawCode == ConnectionsStatusCodes.STATUS_RADIO_ERROR
                    )
                if (shouldRetry) {
                    client.stopAdvertising()
                    mainHandler.postDelayed({
                        attemptStartAdvertising(endpointInfo, gen, retriesLeft - 1, onResult)
                    }, RETRY_DELAY_MS)
                } else {
                    val ok = rawCode == ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING
                    listener?.onAdvertisingResult(ok, diagCode)
                    onResult(ok)
                }
            }
    }

    override fun stopAdvertising() {
        advGeneration.incrementAndGet()
        client.stopAdvertising()
    }

    override fun startDiscovery(onResult: (Boolean) -> Unit) {
        val gen = discGeneration.incrementAndGet()
        val started = java.util.concurrent.atomic.AtomicBoolean(false)
        val launch = {
            if (started.compareAndSet(false, true) && discGeneration.get() == gen) {
                attemptStartDiscovery(gen, retriesLeft = 2, onResult = onResult)
            }
        }
        client.stopDiscovery()
        mainHandler.postDelayed({ launch() }, 100L)
    }

    private fun attemptStartDiscovery(
        gen: Int,
        retriesLeft: Int,
        onResult: (Boolean) -> Unit,
    ) {
        if (discGeneration.get() != gen) return
        val options = DiscoveryOptions.Builder()
            .setStrategy(STRATEGY)
            .build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
            .addOnSuccessListener {
                if (discGeneration.get() == gen) {
                    listener?.onDiscoveryResult(true, 0)
                    onResult(true)
                }
            }
            .addOnFailureListener { err ->
                if (discGeneration.get() != gen) return@addOnFailureListener
                val rawCode = (err as? ApiException)?.statusCode
                val diagCode = rawCode?.coerceAtLeast(0) ?: 999
                val shouldRetry = retriesLeft > 0 && (
                    rawCode == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING ||
                        rawCode == ConnectionsStatusCodes.STATUS_OUT_OF_ORDER_API_CALL ||
                        rawCode == ConnectionsStatusCodes.STATUS_RADIO_ERROR
                    )
                if (shouldRetry) {
                    client.stopDiscovery()
                    mainHandler.postDelayed({
                        attemptStartDiscovery(gen, retriesLeft - 1, onResult)
                    }, RETRY_DELAY_MS)
                } else {
                    val ok = rawCode == ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING
                    listener?.onDiscoveryResult(ok, diagCode)
                    onResult(ok)
                }
            }
    }

    override fun stopDiscovery() {
        discGeneration.incrementAndGet()
        client.stopDiscovery()
    }

    override fun requestConnection(
        localEndpointInfo: ByteArray,
        remoteEndpointId: String,
        onResult: (Boolean) -> Unit,
    ) {
        client.requestConnection(localEndpointInfo, remoteEndpointId, connectionLifecycleCallback)
            .addOnSuccessListener {
                listener?.onRequestConnectionResult(remoteEndpointId, true, 0)
                onResult(true)
            }
            .addOnFailureListener { err ->
                val rawCode = (err as? ApiException)?.statusCode
                val diagCode = rawCode?.coerceAtLeast(0) ?: 999
                if (rawCode == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) {
                    client.disconnectFromEndpoint(remoteEndpointId)
                }
                listener?.onRequestConnectionResult(remoteEndpointId, false, diagCode)
                onResult(false)
            }
    }

    override fun acceptConnection(endpointId: String) {
        client.acceptConnection(endpointId, payloadCallback)
    }

    override fun rejectConnection(endpointId: String) {
        client.rejectConnection(endpointId)
    }

    override fun disconnectFromEndpoint(endpointId: String) {
        activeTxStreamPayloads.remove(endpointId)
        client.disconnectFromEndpoint(endpointId)
    }

    override fun stopAllEndpoints() {
        advGeneration.incrementAndGet()
        discGeneration.incrementAndGet()
        activeTxStreamPayloads.clear()
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
    }

    override fun sendBytes(endpointId: String, bytes: ByteArray) {
        client.sendPayload(endpointId, Payload.fromBytes(bytes))
            .addOnFailureListener { err ->
                val code = (err as? ApiException)?.statusCode
                if (code == ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN) {
                    listener?.onSendFailed(endpointId)
                }
            }
    }

    override fun sendStream(endpointId: String, stream: InputStream) {
        val payload = Payload.fromStream(stream)
        val payloadId = payload.id
        activeTxStreamPayloads[endpointId] = payloadId
        client.sendPayload(endpointId, payload)
            .addOnFailureListener {
                if (activeTxStreamPayloads.remove(endpointId, payloadId)) {
                    listener?.onTxStreamFailed(endpointId)
                }
            }
    }
}
