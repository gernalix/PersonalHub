package com.gernalix.luoghi.capsules.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Looper
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class LocationSample(
    val latitude: Double,
    val longitude: Double,
    val accuracyM: Double?,
    val capturedAt: Long = System.currentTimeMillis(),
)

interface LocationSource {
    suspend fun currentLocation(): LocationSample?
}

class FusedLocationCapsule(
    private val context: Context,
) : LocationSource {
    private val appContext = context.applicationContext
    private val client by lazy { LocationServices.getFusedLocationProviderClient(appContext) }

    override suspend fun currentLocation(): LocationSample? = withContext(Dispatchers.IO) {
        if (!hasLocationPermission(appContext)) return@withContext null
        resolveLocationWithFallback({ currentFusedLocation(Priority.PRIORITY_HIGH_ACCURACY) }, ::lastKnownLocation)
    }

    /** A recent cached fix does not initiate location acquisition. */
    internal suspend fun cachedCoverageLocation(minTime: Long): LocationSample? = withContext(Dispatchers.IO) {
        if (!hasLocationPermission(appContext)) return@withContext null
        withTimeoutOrNull(1_000L) { lastKnownLocation() }
            ?.takeIf { it.isUsableForCoverage(System.currentTimeMillis(), minTime) }
    }

    /** For coarse coverage only, allow one bounded balanced fix when the cache is stale. */
    internal suspend fun coverageLocation(minTime: Long): LocationSample? = withContext(Dispatchers.IO) {
        cachedCoverageLocation(minTime)?.let { return@withContext it }
        if (!hasLocationPermission(appContext)) return@withContext null
        withTimeoutOrNull(5_000L) { currentFusedLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY) }
            ?.takeIf { it.isUsableForCoverage(System.currentTimeMillis(), minTime) }
    }

    /** Balanced, displacement-filtered updates only while the user has an active visit. */
    @SuppressLint("MissingPermission")
    internal fun departureLocations(): Flow<LocationSample> = callbackFlow {
        if (!hasLocationPermission(appContext)) { close(); return@callbackFlow }
        val request = LocationRequest.Builder(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 15_000L)
            .setMinUpdateIntervalMillis(10_000L).setMinUpdateDistanceMeters(10f)
            .setMaxUpdateAgeMillis(0L).setMaxUpdateDelayMillis(0L).build()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.filter { it.time > 0L }.forEach { trySend(it.toSample()) }
            }
        }
        val task = client.requestLocationUpdates(request, callback, Looper.getMainLooper())
        task.addOnFailureListener { close(it) }
        awaitClose { client.removeLocationUpdates(callback) }
    }.buffer(Channel.CONFLATED)

    /** A bounded precise probe, never cached and never a continuous high-accuracy subscription. */
    @SuppressLint("MissingPermission")
    internal suspend fun freshPreciseLocation(): LocationSample? = withTimeoutOrNull(10_000L) {
        if (!hasLocationPermission(appContext)) return@withTimeoutOrNull null
        suspendCancellableCoroutine { continuation ->
            val cancellation = CancellationTokenSource()
            continuation.invokeOnCancellation { cancellation.cancel() }
            val request = CurrentLocationRequest.Builder().setPriority(Priority.PRIORITY_HIGH_ACCURACY)
                .setMaxUpdateAgeMillis(0L).setDurationMillis(9_000L).build()
            client.getCurrentLocation(request, cancellation.token)
                .addOnSuccessListener { continuation.resume(it?.takeIf { fix -> fix.time > 0L }?.toSample()) }
                .addOnFailureListener { continuation.resume(null) }
                .addOnCanceledListener { continuation.resume(null) }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun currentFusedLocation(priority: Int): LocationSample? = suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationTokenSource()
        continuation.invokeOnCancellation { cancellation.cancel() }
        client.getCurrentLocation(priority, cancellation.token)
            .addOnSuccessListener { location -> continuation.resume(location?.toSample()) }
            .addOnFailureListener { continuation.resume(null) }
            .addOnCanceledListener { continuation.resume(null) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun lastKnownLocation(): LocationSample? = suspendCancellableCoroutine { continuation ->
        client.lastLocation
            .addOnSuccessListener { location -> continuation.resume(location?.toSample()) }
            .addOnFailureListener { continuation.resume(null) }
            .addOnCanceledListener { continuation.resume(null) }
    }

    private fun Location.toSample(): LocationSample =
        LocationSample(
            latitude = latitude,
            longitude = longitude,
            accuracyM = if (hasAccuracy()) accuracy.toDouble() else null,
            capturedAt = time.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )

    companion object {
        fun hasLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}

/** A slow fresh fix must not consume the separate cached-fix fallback budget. */
internal suspend fun resolveLocationWithFallback(
    current: suspend () -> LocationSample?,
    lastKnown: suspend () -> LocationSample?,
    currentTimeoutMs: Long = 6_000L,
    fallbackTimeoutMs: Long = 1_000L,
    now: () -> Long = System::currentTimeMillis,
): LocationSample? {
    val fresh = withTimeoutOrNull(currentTimeoutMs) { current() }
    if (fresh != null && fresh.isUsable(now())) return fresh
    return withTimeoutOrNull(fallbackTimeoutMs) { lastKnown() }?.takeIf { it.isUsable(now()) }
}

private fun LocationSample.isUsable(nowMs: Long): Boolean =
    latitude.isFinite() && latitude in -90.0..90.0 &&
        longitude.isFinite() && longitude in -180.0..180.0 &&
        capturedAt > 0L && (nowMs - capturedAt) in 0L..120_000L &&
        (accuracyM == null || (accuracyM.isFinite() && accuracyM > 0.0 && accuracyM <= 50.0))

internal fun LocationSample.isUsableForCoverage(now: Long, minTime: Long = 0): Boolean =
    latitude in -90.0..90.0 && longitude in -180.0..180.0 &&
        capturedAt >= minTime && now - capturedAt in 0L..120_000L &&
        accuracyM?.let { it in 0.1..300.0 } == true
