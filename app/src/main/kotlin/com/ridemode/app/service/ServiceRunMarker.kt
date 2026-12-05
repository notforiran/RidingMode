package com.ridemode.app.service

import java.io.File

/**
 * Persists a lightweight flag while the foreground service is running so that on the next
 * app launch we can detect if Android killed the service ("Stopped by system", ADR-006).
 */
class ServiceRunMarker(private val flagFile: File) {

    fun markRunning() {
        try {
            flagFile.parentFile?.mkdirs()
            flagFile.writeText(System.currentTimeMillis().toString())
        } catch (_: Exception) {
        }
    }

    fun clear() {
        try {
            if (flagFile.exists()) flagFile.delete()
        } catch (_: Exception) {
        }
    }

    fun wasRunning(): Boolean = flagFile.exists()
}
