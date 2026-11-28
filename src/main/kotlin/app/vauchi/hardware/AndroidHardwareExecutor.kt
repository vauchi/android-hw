// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.hardware

import android.app.NotificationChannel
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.vauchi.contract.Command
import app.vauchi.contract.DeliveryError
import app.vauchi.contract.Event
import app.vauchi.hardware.audio.AndroidAudioPort
import app.vauchi.hardware.ble.AndroidBleCentralPlatform
import app.vauchi.hardware.ble.AndroidBleGattScheduler
import app.vauchi.hardware.ble.AndroidBlePeripheralPlatform
import app.vauchi.hardware.ble.AndroidBleScanPort
import app.vauchi.hardware.ble.BleCentralLimits
import app.vauchi.hardware.ble.BleCentralRuntime
import app.vauchi.hardware.ble.BleEventSink
import app.vauchi.hardware.ble.BlePeripheralLimits
import app.vauchi.hardware.ble.BlePeripheralRuntime
import app.vauchi.hardware.ble.BleScanLimits
import app.vauchi.hardware.camera.CameraController
import app.vauchi.hardware.camera.CameraPort
import app.vauchi.hardware.direct.AndroidDirectPlatform
import app.vauchi.hardware.direct.DirectProcessFault
import app.vauchi.hardware.direct.DirectRuntime
import app.vauchi.hardware.location.AndroidLocationPort
import app.vauchi.hardware.motion.AndroidMotionPort
import app.vauchi.hardware.network.AndroidLocalAddressPort
import app.vauchi.hardware.network.AndroidNetworkCostPort
import app.vauchi.hardware.nfc.AndroidNfcPort
import app.vauchi.hardware.nfc.NfcReaderHost
import app.vauchi.hardware.notifications.AndroidNotificationPort
import app.vauchi.hardware.security.AndroidBiometricUnlockPort
import app.vauchi.hardware.security.AndroidUserPresencePort
import app.vauchi.hardware.storage.AndroidRestorableStatePort
import app.vauchi.hardware.wakeup.AndroidWakeupPort
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor

/**
 * [eventsExecutor] serializes callbacks with the host's command execution and close.
 * [onEvent] admits observations to the host-owned bounded inbox on the native
 * callback thread; it must not dispatch Core or retain an unbounded backlog.
 * Refusing admission terminates native work; the host retains recovery policy.
 */
class AndroidHardwareExecutor(
    context: Context,
    cameraPort: CameraPort,
    eventsExecutor: Executor,
    readerHost: NfcReaderHost? = null,
    private val userPresence: AndroidUserPresencePort? = null,
    notificationIntent: Intent? = null,
    notificationChannels: List<NotificationChannel> = emptyList(),
    notificationChannelBindings: Map<String, String> = emptyMap(),
    private val biometricUnlock: AndroidBiometricUnlockPort? = null,
    blePeripheralLimits: BlePeripheralLimits = BlePeripheralLimits(),
    bleScanLimits: BleScanLimits = BleScanLimits(),
    bleCentralLimits: BleCentralLimits = BleCentralLimits(),
    private val onEvent: (Event) -> Boolean,
) : AutoCloseable {
    private val guard = Any()
    private val main = ContextCompat.getMainExecutor(context.applicationContext)
    private var closed = false
    private var boundLifecycle: Lifecycle? = null
    private val lifecycleObserver =
        LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) close()
        }
    private val camera = CameraController(cameraPort, ::deliver)
    private val wakeup = AndroidWakeupPort(::deliver)
    private val motion = AndroidMotionPort(context, ::deliver)
    private val ble = AndroidBleScanPort(context, BleEventSink(::deliverHardware), eventsExecutor, bleScanLimits)
    private val bleCentral =
        BleCentralRuntime(
            AndroidBleCentralPlatform(context, bleCentralLimits, ble::scannedDevice),
            ::deliverHardware,
            AndroidBleGattScheduler(),
            bleCentralLimits,
        )
    private val blePeripheral =
        BlePeripheralRuntime(
            AndroidBlePeripheralPlatform(context, blePeripheralLimits),
            ::deliverHardware,
            blePeripheralLimits,
        )
    private val audio = AndroidAudioPort(context, ::deliver, eventsExecutor)
    private val direct = DirectRuntime(AndroidDirectPlatform(context, eventsExecutor), ::deliverHardware, DirectProcessFault.process)
    private val nfc = AndroidNfcPort(context, ::deliver, readerHost, eventsExecutor)
    private val state = AndroidRestorableStatePort(context, ::deliver)
    private val location = AndroidLocationPort(context, ::deliver)
    private val networkCost = AndroidNetworkCostPort(context, ::deliver)
    private val localAddress = AndroidLocalAddressPort(context, ::deliver)
    private val notifications =
        notificationIntent?.let {
            AndroidNotificationPort(context, it, notificationChannels, ::deliver, notificationChannelBindings)
        }
    private var locationLease: AutoCloseable? = null
    private var authentication: CompletableJob? = null
    private val capabilities =
        AndroidCapabilityProbe(context, audio::capability, motion::isAvailable) {
            userPresence?.canSealUserPresence() == true
        }

    fun readRestorableState(): String? = synchronized(guard) { if (closed) null else state.read() }

    /**
     * Bind on Android's main thread. Destruction closes this owner; foreground
     * policy remains with Core and the native ports. A different live host or
     * a closed owner refuses attachment; binding the same host is idempotent.
     */
    fun bindToLifecycle(lifecycle: Lifecycle): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Lifecycle binding requires main thread" }
        synchronized(guard) {
            if (closed) return false
            if (boundLifecycle != null) return boundLifecycle === lifecycle
            boundLifecycle = lifecycle
        }
        try {
            if (lifecycle.currentState == Lifecycle.State.DESTROYED) {
                close()
                return false
            }
            lifecycle.addObserver(lifecycleObserver)
            return synchronized(guard) { !closed }
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun reportCapabilities(): Boolean {
        if (synchronized(guard) { closed }) return false
        return deliver(Event.HardwareCapabilitiesReported(capabilities.detect()))
    }

    fun startNetworkCostObservation(): Boolean {
        if (synchronized(guard) { closed }) return false
        // Native publication acquires the owner after its port; do not reverse that lock order.
        val started = networkCost.start()
        return synchronized(guard) { started && !closed }
    }

    fun startLocalAddressObservation(): Boolean {
        if (synchronized(guard) { closed }) return false
        val started = localAddress.start()
        return synchronized(guard) { started && !closed }
    }

    suspend fun executeAsync(command: Command): Boolean {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        if (command !is Command.CreateUserPresenceSecret && command !is Command.RevealUserPresenceSecret &&
            command != Command.RequestBiometricUnlock
        ) {
            return execute(command)
        }
        val operation = Job(caller[Job])
        val admitted =
            synchronized(guard) {
                if (closed || authentication != null) {
                    false
                } else {
                    authentication = operation
                    true
                }
            }
        if (!admitted) {
            operation.complete()
            return false
        }
        try {
            withContext(operation) {
                val event =
                    when (command) {
                        Command.RequestBiometricUnlock -> {
                            val port = biometricUnlock
                            if (port == null) Event.HardwareUnavailable("biometric") else port.unlock()
                        }

                        else -> {
                            userPresence?.execute(command) ?: Event.HardwareUnavailable("user_presence")
                        }
                    }
                currentCoroutineContext().ensureActive()
                if (event != null) deliver(event)
            }
            return true
        } finally {
            synchronized(guard) { if (authentication === operation) authentication = null }
            operation.complete()
        }
    }

    fun execute(command: Command): Boolean =
        synchronized(guard) {
            if (closed) return false
            if (command is Command.PostNotification) {
                val port = notifications
                if (port == null) deliver(Event.HardwareUnavailable("notifications")) else port.execute(command)
                return true
            }
            if (command is Command.LocationRequest) {
                val previous = locationLease
                locationLease = null
                release(previous)
                if (!closed) locationLease = location.request(command, ::deliver)
                return true
            }
            camera.execute(command) || wakeup.execute(command) || motion.execute(command) ||
                ble.execute(command) || blePeripheral.execute(command) || bleCentral.execute(command) || audio.execute(command) ||
                nfc.execute(command) || direct.execute(command) ||
                state.execute(command)
        }

    override fun close() {
        val (location, prompt) =
            synchronized(guard) {
                if (closed) return
                closed = true
                Pair(locationLease, authentication).also {
                    locationLease = null
                    authentication = null
                }
            }
        prompt?.cancel()
        // Native callbacks can hold adapter locks; cleanup returns to the Android owner.
        main.execute {
            val lifecycle = synchronized(guard) { boundLifecycle.also { boundLifecycle = null } }
            release(AutoCloseable { lifecycle?.removeObserver(lifecycleObserver) })
            listOfNotNull(
                location,
                networkCost,
                localAddress,
                camera,
                wakeup,
                motion,
                ble,
                blePeripheral,
                bleCentral,
                direct,
                audio,
                nfc,
            ).forEach(::release)
        }
    }

    private fun deliver(event: Event): Boolean {
        val accepted =
            synchronized(guard) {
                if (closed) return false
                try {
                    onEvent(event)
                } catch (_: Exception) {
                    false
                }
            }
        if (!accepted) close()
        return accepted
    }

    private fun deliverHardware(event: () -> Event?): DeliveryError? {
        val result: DeliveryError? =
            synchronized(guard) {
                if (closed) return@synchronized DeliveryError.Closed
                try {
                    val observation = event() ?: return@synchronized DeliveryError.Inactive
                    if (onEvent(observation)) null else DeliveryError.Full
                } catch (_: Exception) {
                    DeliveryError.Full
                }
            }
        if (result == DeliveryError.Full) close()
        return result
    }

    private fun release(resource: AutoCloseable?) {
        try {
            resource?.close()
        } catch (_: Exception) {
            deliver(Event.HardwareError("release_failed", "hardware"))
        }
    }
}
