package com.ridemode.app.intercom.net

import com.ridemode.app.intercom.core.LinkQuality
import java.io.InputStream

interface TransportListener {
    fun onEndpointFound(endpointId: String, endpointInfo: ByteArray)
    fun onEndpointLost(endpointId: String)
    fun onConnectionInitiated(
        endpointId: String,
        authBind: ByteArray,
        isIncomingConnection: Boolean,
        endpointInfo: ByteArray,
    )
    fun onConnectionResult(endpointId: String, success: Boolean)
    fun onConnectionResultWithCode(endpointId: String, success: Boolean, statusCode: Int) {
        onConnectionResult(endpointId, success)
    }
    fun onDisconnected(endpointId: String)
    fun onBandwidthChanged(endpointId: String, quality: LinkQuality)
    fun onBytesReceived(endpointId: String, bytes: ByteArray)
    fun onStreamReceived(endpointId: String, stream: InputStream)
    fun onTxStreamFailed(endpointId: String) {}
    fun onSendFailed(endpointId: String) {}
    fun onAdvertisingResult(ok: Boolean, statusCode: Int) {}
    fun onDiscoveryResult(ok: Boolean, statusCode: Int) {}
    fun onRequestConnectionResult(endpointId: String, ok: Boolean, statusCode: Int) {}
}

interface IntercomTransport {
    fun setListener(listener: TransportListener?)
    fun startAdvertising(endpointInfo: ByteArray, onResult: (Boolean) -> Unit = {})
    fun stopAdvertising()
    fun startDiscovery(onResult: (Boolean) -> Unit = {})
    fun stopDiscovery()
    fun requestConnection(localEndpointInfo: ByteArray, remoteEndpointId: String, onResult: (Boolean) -> Unit = {})
    fun acceptConnection(endpointId: String)
    fun rejectConnection(endpointId: String)
    fun disconnectFromEndpoint(endpointId: String)
    fun stopAllEndpoints()
    fun sendBytes(endpointId: String, bytes: ByteArray)
    fun sendStream(endpointId: String, stream: InputStream)
}
