package com.lpkm.signal

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class TelemetryService : Service() {
    private val store by lazy { SettingsStore(this) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val decoder = BoardDecoder()
    private val commands = ArrayDeque<String>()
    private var snapshot = Telemetry()
    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var currentAddress: String? = null
    private var currentName: String? = null
    private var connected = false
    private var connecting = false
    private var running = false
    private var writeBusy = false
    private var commandInFlight: String? = null
    private var notifyAttempts = 0
    private var lastBytes: ByteArray? = null
    private var lastAt = 0L
    private var lastLogAt = 0L
    private var vehicleBusy = false
    private var vehicleToken = 0
    private var vehicleCommand: String? = null
    private var listNeeded = false
    private var desiredVehicleId: String? = null
    private var confirmedVehicleId: String? = null
    private var usbTransport = false
    private var usbHold = false
    private var usbReady = false
    private var wifiTransport = false
    private var wifiRunning = false
    private var wifi: WifiBoard? = null
    private lateinit var usb: UsbBoard
    private val lastButtonAt = LongArray(3)

    private val wakeLock by lazy {
        (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "signal:telemetry")
            .apply { setReferenceCounted(false) }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post { handleConnection(gatt, status, newState) }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail(getString(R.string.no_service))
                    return@post
                }
                enableTelemetry(gatt)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt || connected) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    markConnected()
                } else if (notifyAttempts < 5) {
                    mainHandler.postDelayed({ writeNotify(gatt) }, 300L)
                } else {
                    Log.w(TAG, "CCCD status=$status, всё равно жду телеметрию")
                    markConnected()
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt) return@post
                writeBusy = false
                mainHandler.removeCallbacks(writeTimeout)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    commandInFlight?.let { commands.addFirst(it) }
                }
                commandInFlight = null
                pumpCommands()
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val copy = value.copyOf()
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt) return@post
                ingest(copy)
            }
        }

        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val value = characteristic.value ?: return
            val copy = value.copyOf()
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt) return@post
                ingest(copy)
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val copy = value.copyOf()
            mainHandler.post {
                if (gatt != this@TelemetryService.gatt) return@post
                ingest(copy)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        ensureChannel(this)
        if (!wakeLock.isHeld) wakeLock.acquire()
        usb = UsbBoard(this, usbListener)
        usb.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = true
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(getString(R.string.notif_waiting)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось поднять службу", error)
            stopSelf()
            return START_NOT_STICKY
        }

        val saved = SettingsStore(this).load()
        val address = intent?.getStringExtra(EXTRA_ADDRESS)?.takeIf { it.isNotBlank() }
            ?: saved?.deviceAddress
        val name = intent?.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() }
            ?: saved?.deviceName
            ?: address

        if (intent == null && saved?.autostart == true) {
            bringDashboardForward()
        }
        if (!address.isNullOrBlank() && address != currentAddress) {
            confirmedVehicleId = null
            desiredVehicleId = null
            listNeeded = false
            TelemetryBus.publishVehicles(TelemetryBus.Vehicles())
            SettingsStore(this).saveVehicle("", "")
        }
        acceptVehicleIntent(intent)
        when (saved?.link ?: BoardLink.BLUETOOTH) {
            BoardLink.WIFI -> {
                releaseUsbTransport()
                startWifi()
                return START_STICKY
            }
            BoardLink.USB -> {
                stopWifi()
                if (usbTransport) {
                    if (!address.isNullOrBlank()) {
                        currentAddress = address
                        currentName = name ?: address
                    }
                    return START_STICKY
                }
                if (usbReady) {
                    onUsbSession()
                    return START_STICKY
                }
                if (!usbHold) {
                    usbHold = true
                    closeGatt()
                    connecting = false
                    connected = false
                }
                TelemetryBus.setLink(
                    TelemetryBus.Link.Status.CONNECTING,
                    getString(R.string.status_usb_waiting),
                )
                updateNotification(getString(R.string.status_usb_waiting))
                return START_STICKY
            }
            BoardLink.BLUETOOTH -> {
                val wasWifi = wifiRunning || wifiTransport
                stopWifi()
                releaseUsbTransport()
                usbHold = false
                if (wasWifi) {
                    connected = false
                    connecting = false
                    stopSession()
                }
            }
        }

        if (address.isNullOrBlank()) {
            TelemetryBus.setLink(TelemetryBus.Link.Status.DISCONNECTED, getString(R.string.link_idle))
            return START_STICKY
        }
        if (address == currentAddress && (connected || connecting)) return START_STICKY

        currentAddress = address
        currentName = name ?: address
        beginConnect()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        mainHandler.removeCallbacksAndMessages(RETRY)
        mainHandler.removeCallbacksAndMessages(TIMEOUT)
        if (::usb.isInitialized) usb.stop()
        stopWifi()
        closeGatt()
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    @SuppressLint("MissingPermission")
    private fun beginConnect() {
        if (!running || usbTransport || wifiRunning) return
        mainHandler.removeCallbacksAndMessages(RETRY)
        mainHandler.removeCallbacksAndMessages(TIMEOUT)
        closeGatt()
        val address = currentAddress ?: return
        val label = currentName ?: address
        connecting = true
        connected = false
        decoder.reset()
        stopSession()

        if (!hasConnectPermission()) {
            connecting = false
            TelemetryBus.setLink(TelemetryBus.Link.Status.ERROR, getString(R.string.bt_permission))
            updateNotification(getString(R.string.bt_permission))
            return
        }

        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            connecting = false
            TelemetryBus.setLink(TelemetryBus.Link.Status.ERROR, getString(R.string.bt_disabled))
            updateNotification(getString(R.string.bt_disabled))
            scheduleRetry()
            return
        }

        TelemetryBus.setLink(
            TelemetryBus.Link.Status.CONNECTING,
            getString(R.string.status_connecting, label),
        )
        updateNotification(getString(R.string.status_connecting, label))
        try {
            val device = adapter.getRemoteDevice(address)
            gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
            armTimeout()
        } catch (error: Exception) {
            Log.w(TAG, "connectGatt", error)
            connecting = false
            fail(error.message ?: getString(R.string.status_error, -1))
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleConnection(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (usbTransport || gatt != this.gatt) return
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            mainHandler.removeCallbacksAndMessages(TIMEOUT)
            val link = gatt
            mainHandler.postDelayed({
                if (link != this.gatt || connected) return@postDelayed
                if (!link.discoverServices()) fail(getString(R.string.no_service))
            }, 400L)
            return
        }
        connecting = false
        connected = false
        closeGatt()
        val message = if (status == BluetoothGatt.GATT_SUCCESS) {
            getString(R.string.status_disconnected)
        } else {
            getString(R.string.status_error, status)
        }
        TelemetryBus.setLink(
            if (status == BluetoothGatt.GATT_SUCCESS) {
                TelemetryBus.Link.Status.DISCONNECTED
            } else {
                TelemetryBus.Link.Status.ERROR
            },
            message,
        )
        updateNotification(message)
        scheduleRetry()
    }

    @SuppressLint("MissingPermission")
    private fun enableTelemetry(gatt: BluetoothGatt) {
        val service = gatt.getService(SignalBle.SERVICE_UUID)
        val tx = service?.getCharacteristic(SignalBle.TX_UUID)
        val rx = service?.getCharacteristic(SignalBle.RX_UUID)
        if (tx == null || rx == null) {
            fail(getString(R.string.no_service))
            return
        }
        txChar = tx
        rxChar = rx
        gatt.setCharacteristicNotification(tx, true)
        notifyAttempts = 0
        mainHandler.postDelayed({
            if (gatt == this.gatt && !connected) writeNotify(gatt)
        }, 200L)
    }

    @SuppressLint("MissingPermission")
    private fun writeNotify(gatt: BluetoothGatt) {
        if (gatt != this.gatt || connected) return
        val tx = txChar ?: return
        val descriptor = tx.getDescriptor(SignalBle.CCCD_UUID)
        if (descriptor == null) {
            markConnected()
            return
        }
        notifyAttempts += 1
        if (writeNotifyDescriptor(gatt, descriptor)) return
        if (notifyAttempts < 5) {
            mainHandler.postDelayed({ writeNotify(gatt) }, 300L)
        } else {
            Log.w(TAG, "writeDescriptor не принят, всё равно включаю телеметрию")
            markConnected()
        }
    }

    private fun markConnected() {
        connecting = false
        connected = true
        mainHandler.removeCallbacksAndMessages(TIMEOUT)
        mainHandler.removeCallbacksAndMessages(RETRY)
        val message = when {
            usbTransport -> getString(R.string.status_usb)
            wifiTransport -> getString(R.string.status_wifi)
            else -> getString(R.string.status_connected, currentName ?: currentAddress.orEmpty())
        }
        TelemetryBus.setLink(TelemetryBus.Link.Status.CONNECTED, message)
        updateNotification(message)
        enqueueCommand(SignalProtocol.CMD_TELM)
        listNeeded = true
        pumpVehicle()
        mainHandler.removeCallbacks(pulsRunnable)
        mainHandler.postDelayed(pulsRunnable, 1_000L)
    }

    private val pulsRunnable = object : Runnable {
        override fun run() {
            if (!running || !connected) return
            enqueueCommand(SignalProtocol.CMD_PULS)
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    private val writeTimeout = Runnable {
        val command = commandInFlight
        writeBusy = false
        commandInFlight = null
        if (command != null) commands.addFirst(command)
        pumpCommands()
    }

    private val pumpRetry = Runnable { pumpCommands() }

    private fun enqueueCommand(command: String) {
        if (wifiTransport) {
            dispatchWifi(command)
            return
        }
        if (command == SignalProtocol.CMD_PULS && commands.lastOrNull() == SignalProtocol.CMD_PULS) return
        if (command == SignalProtocol.CMD_VLST && (commandInFlight == command || commands.contains(command))) return
        commands.addLast(command)
        pumpCommands()
    }

    private fun acceptVehicleIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_VEHICLES -> listNeeded = true
            ACTION_SELECT -> {
                val id = intent.getStringExtra(EXTRA_VEHICLE)?.trim().orEmpty()
                if (SignalProtocol.vset(id) != null) desiredVehicleId = id
            }
            else -> return
        }
        pumpVehicle()
    }

    private fun pumpVehicle() {
        if (!connected || vehicleBusy) return
        val desired = desiredVehicleId
        if (desired != null && desired != confirmedVehicleId) {
            val command = SignalProtocol.vset(desired) ?: run {
                desiredVehicleId = null
                return
            }
            startVehicleCommand(command)
            return
        }
        if (listNeeded) {
            listNeeded = false
            startVehicleCommand(SignalProtocol.CMD_VLST)
        }
    }

    private fun startVehicleCommand(command: String) {
        vehicleBusy = true
        vehicleCommand = command
        val token = ++vehicleToken
        mainHandler.postDelayed({
            if (token != vehicleToken || !vehicleBusy) return@postDelayed
            Log.w(TAG, "плата не ответила на команду мотоцикла")
            val selectFailed = vehicleCommand?.startsWith("VSET:") == true
            vehicleCommand = null
            vehicleBusy = false
            if (selectFailed) {
                desiredVehicleId = null
                TelemetryBus.publishVehicleFailure()
            }
            pumpVehicle()
        }, 2_000L)
        enqueueCommand(command)
    }

    private fun finishVehicleCommand() {
        if (vehicleBusy) {
            vehicleToken += 1
            vehicleBusy = false
            vehicleCommand = null
        }
        pumpVehicle()
    }

    private fun handleReply(raw: String) {
        when (val message = parseVehicleReply(raw)) {
            is VehicleMessage.Catalog -> {
                val name = message.vehicles.firstOrNull { it.id == message.currentId }?.name
                confirmedVehicleId = message.currentId
                if (desiredVehicleId == message.currentId) desiredVehicleId = null
                publishVehicles(message.vehicles, message.currentId, name, loaded = true)
            }
            is VehicleMessage.Current -> {
                confirmedVehicleId = message.id
                if (desiredVehicleId == message.id) desiredVehicleId = null
                val choices = TelemetryBus.vehicles.choices.map { choice ->
                    if (choice.id == message.id) choice.copy(name = message.name) else choice
                }
                publishVehicles(choices, message.id, message.name, loaded = choices.isNotEmpty())
            }
            VehicleMessage.Rejected -> {
                desiredVehicleId = null
                TelemetryBus.publishVehicleFailure()
            }
            null -> Log.d(TAG, "непонятный ответ платы: $raw")
        }
    }

    private fun publishVehicles(
        choices: List<VehicleChoice>,
        currentId: String?,
        currentName: String?,
        loaded: Boolean,
    ) {
        val name = currentName?.ifBlank { null } ?: choices.firstOrNull { it.id == currentId }?.name
        TelemetryBus.publishVehicles(
            TelemetryBus.Vehicles(
                choices = choices,
                currentId = currentId,
                currentName = name,
                loaded = loaded || TelemetryBus.vehicles.loaded,
            ),
        )
        if (!currentId.isNullOrBlank()) {
            SettingsStore(this).saveVehicle(currentId, name ?: currentId)
        }
    }

    @SuppressLint("MissingPermission")
    private fun pumpCommands() {
        if (writeBusy || !connected) return
        if (usbTransport) {
            while (commands.isNotEmpty()) {
                val command = commands.removeFirst()
                if (!usb.write(command.toByteArray(Charsets.US_ASCII))) {
                    commands.addFirst(command)
                    mainHandler.postDelayed(pumpRetry, 200L)
                    return
                }
            }
            return
        }
        val link = gatt ?: return
        val rx = rxChar ?: return
        val command = commands.removeFirstOrNull() ?: return
        commandInFlight = command
        writeBusy = true
        mainHandler.postDelayed(writeTimeout, 1_200L)
        if (!writeCommand(link, rx, command.toByteArray(Charsets.US_ASCII))) {
            writeBusy = false
            commandInFlight = null
            mainHandler.removeCallbacks(writeTimeout)
            commands.addFirst(command)
            mainHandler.postDelayed(pumpRetry, 200L)
        }
    }

    private fun stopSession() {
        mainHandler.removeCallbacks(pulsRunnable)
        mainHandler.removeCallbacks(writeTimeout)
        mainHandler.removeCallbacks(pumpRetry)
        commands.clear()
        writeBusy = false
        commandInFlight = null
        notifyAttempts = 0
        vehicleBusy = false
        vehicleToken += 1
        vehicleCommand = null
    }

    private fun fail(message: String) {
        connecting = false
        connected = false
        TelemetryBus.setLink(TelemetryBus.Link.Status.ERROR, message)
        updateNotification(message)
        scheduleRetry()
    }

    private fun scheduleRetry() {
        if (usbTransport || wifiRunning || !running || currentAddress.isNullOrBlank()) return
        mainHandler.removeCallbacksAndMessages(RETRY)
        mainHandler.postDelayed({ beginConnect() }, RETRY, 3_000L)
    }

    private fun armTimeout() {
        mainHandler.removeCallbacksAndMessages(TIMEOUT)
        mainHandler.postDelayed({
            if (!connected && running) {
                TelemetryBus.setLink(TelemetryBus.Link.Status.ERROR, getString(R.string.connect_timeout))
                beginConnect()
            }
        }, TIMEOUT, 12_000L)
    }

    private fun ingest(value: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastBytes
        if (previous != null && previous.contentEquals(value) && now - lastAt < 30) return
        lastBytes = value
        lastAt = now

        val batch = decoder.append(value)
        if (batch.replies.isNotEmpty()) {
            for (reply in batch.replies) handleReply(reply)
            finishVehicleCommand()
        }
        if (batch.frames.isEmpty()) return
        var telemetryChanged = false
        for ((param, sampleValue) in batch.frames) {
            when (param) {
                SignalProtocol.BUTTON_1 -> if (sampleValue != 0) onBoardButton(1)
                SignalProtocol.BUTTON_2 -> if (sampleValue != 0) onBoardButton(2)
                else -> {
                    snapshot = snapshot.withFrame(param, sampleValue)
                    telemetryChanged = true
                }
            }
        }
        if (!telemetryChanged) return
        if (now - lastLogAt > 1_000) {
            lastLogAt = now
            Log.d(TAG, "telemetry rpm=${snapshot.rpm} speed=${snapshot.speed} gear=${snapshot.gear}")
            updateNotification(
                "rpm ${snapshot.rpm?.toInt() ?: "—"} · ${snapshot.speed?.toInt() ?: "—"} км/ч",
            )
        }
        TelemetryBus.publish(snapshot)
    }

    private fun onBoardButton(which: Int) {
        if (which != 1 && which != 2) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastButtonAt[which] < BUTTON_GAP_MS) return
        lastButtonAt[which] = now
        val file = store.switchScreen(if (which == 1) 1 else -1) ?: return
        Log.i(TAG, "кнопка $which → $file")
        TelemetryBus.publishScreen(file)
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        stopSession()
        val old = gatt
        gatt = null
        txChar = null
        rxChar = null
        try {
            old?.disconnect()
        } catch (_: Exception) {
        }
        mainHandler.postDelayed({
            try {
                old?.close()
            } catch (_: Exception) {
            }
        }, 250L)
    }

    private fun bringDashboardForward() {
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            startActivity(launch)
        } catch (error: Exception) {
            Log.w(TAG, "Не удалось вернуть панель на экран", error)
        }
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val launch = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            1,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_signal)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private fun hasConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(this, android.Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun writeNotifyDescriptor(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.copyOf()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            descriptor.value = value
            gatt.writeDescriptor(descriptor)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCommand(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = writeType
            characteristic.value = value
            gatt.writeCharacteristic(characteristic)
        }
    }

    private val usbListener = object : UsbBoard.Listener {
        override fun onPortOpen() {
            mainHandler.post { if (boardLink() == BoardLink.USB) onUsbWaiting() }
        }

        override fun onSessionUp() {
            mainHandler.post {
                usbReady = true
                if (boardLink() == BoardLink.USB) onUsbSession()
            }
        }

        override fun onLogMode() {
            mainHandler.post { if (boardLink() == BoardLink.USB) onUsbLogs() }
        }

        override fun onPortClosed() {
            mainHandler.post {
                usbReady = false
                if (boardLink() == BoardLink.USB) onUsbDown()
            }
        }

        override fun onBytes(data: ByteArray) {
            val copy = data.copyOf()
            mainHandler.post { if (usbTransport) ingest(copy) }
        }
    }

    private fun onUsbWaiting() {
        if (!running || usbTransport || connected || connecting) return
        TelemetryBus.setLink(TelemetryBus.Link.Status.CONNECTING, getString(R.string.status_usb_waiting))
        updateNotification(getString(R.string.status_usb_waiting))
    }

    private fun onUsbLogs() {
        if (!running || usbTransport || connected || connecting) return
        TelemetryBus.setLink(TelemetryBus.Link.Status.DISCONNECTED, getString(R.string.status_usb_logs))
        updateNotification(getString(R.string.status_usb_logs))
    }

    private fun onUsbSession() {
        if (!running) return
        if (usbTransport && connected) {
            decoder.reset()
            enqueueCommand(SignalProtocol.CMD_TELM)
            return
        }
        usbTransport = true
        mainHandler.removeCallbacksAndMessages(RETRY)
        mainHandler.removeCallbacksAndMessages(TIMEOUT)
        closeGatt()
        connecting = false
        decoder.reset()
        snapshot = Telemetry()
        markConnected()
    }

    private fun onUsbDown() {
        if (!running || !usbTransport) return
        usbTransport = false
        connected = false
        connecting = false
        stopSession()
        decoder.reset()
        snapshot = Telemetry()
        if (boardLink() == BoardLink.USB) {
            TelemetryBus.setLink(
                TelemetryBus.Link.Status.CONNECTING,
                getString(R.string.status_usb_waiting),
            )
            updateNotification(getString(R.string.status_usb_waiting))
            return
        }
        if (!currentAddress.isNullOrBlank()) {
            beginConnect()
            return
        }
        TelemetryBus.setLink(TelemetryBus.Link.Status.DISCONNECTED, getString(R.string.link_idle))
        updateNotification(getString(R.string.notif_waiting))
    }

    private fun boardLink(): BoardLink {
        return SettingsStore(this).load()?.link ?: BoardLink.BLUETOOTH
    }

    private fun releaseUsbTransport() {
        if (!usbTransport) return
        usbTransport = false
        connected = false
        connecting = false
        stopSession()
        snapshot = Telemetry()
    }

    private fun startWifi() {
        usbHold = false
        if (gatt != null) closeGatt()
        if (wifi == null) wifi = WifiBoard(this, wifiListener)
        if (wifiRunning) return
        wifiRunning = true
        connecting = true
        connected = false
        wifiTransport = false
        val message = getString(R.string.status_wifi_waiting)
        TelemetryBus.setLink(TelemetryBus.Link.Status.CONNECTING, message)
        updateNotification(message)
        wifi?.start()
    }

    private fun stopWifi() {
        val board = wifi
        wifi = null
        wifiRunning = false
        wifiTransport = false
        board?.stop()
    }

    private fun dispatchWifi(command: String) {
        when {
            command == SignalProtocol.CMD_VLST -> wifi?.requestVehicles()
            command.startsWith("VSET:") -> wifi?.selectVehicle(command.removePrefix("VSET:").trimEnd(';'))
        }
    }

    private fun applyWifiState(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        val lights = when (json.optString("lights")) {
            "габариты" -> 1
            "ближний" -> 2
            "дальний" -> 3
            else -> 0
        }
        snapshot = Telemetry(
            rpm = jsonNumber(json, "rpm"),
            speed = jsonNumber(json, "speed"),
            temp = jsonNumber(json, "temp"),
            fuel = jsonNumber(json, "fuel"),
            gear = json.optString("gear").ifBlank { null },
            lights = lights,
            turnLeft = json.optBoolean("left"),
            turnRight = json.optBoolean("right"),
        )
        val now = SystemClock.elapsedRealtime()
        if (now - lastLogAt > 1_000) {
            lastLogAt = now
            updateNotification(
                "rpm ${snapshot.rpm?.toInt() ?: "—"} · ${snapshot.speed?.toInt() ?: "—"} км/ч",
            )
        }
        TelemetryBus.publish(snapshot)
    }

    private fun jsonNumber(json: JSONObject, key: String): Double? {
        if (!json.has(key) || json.isNull(key)) return null
        val value = json.optDouble(key)
        return value.takeIf { !value.isNaN() }
    }

    private val wifiListener = object : WifiBoard.Listener {
        override fun onWaiting() {
            mainHandler.post {
                if (!wifiRunning) return@post
                val lost = wifiTransport || connected
                wifiTransport = false
                connected = false
                connecting = true
                stopSession()
                val message = getString(if (lost) R.string.status_wifi_lost else R.string.status_wifi_waiting)
                TelemetryBus.setLink(TelemetryBus.Link.Status.CONNECTING, message)
                updateNotification(message)
            }
        }

        override fun onReady() {
            mainHandler.post {
                if (!wifiRunning) return@post
                wifiTransport = true
                if (!connected) markConnected()
            }
        }

        override fun onState(json: String) {
            mainHandler.post {
                if (!wifiRunning || !wifiTransport) return@post
                applyWifiState(json)
            }
        }

        override fun onText(json: String) {
            mainHandler.post {
                if (!wifiTransport) return@post
                handleReply(json)
                finishVehicleCommand()
            }
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val manager = getSystemService(BluetoothManager::class.java) ?: return null
        return manager.adapter
    }

    companion object {
        private const val TAG = "Signal"
        private const val CHANNEL_ID = "signal_link"
        private const val NOTIFICATION_ID = 42
        private const val BUTTON_GAP_MS = 80L
        private const val EXTRA_ADDRESS = "address"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_VEHICLE = "vehicle"
        private const val ACTION_VEHICLES = "com.lpkm.signal.VEHICLES"
        private const val ACTION_SELECT = "com.lpkm.signal.SELECT_VEHICLE"
        private val RETRY = Any()
        private val TIMEOUT = Any()

        fun ensureChannel(context: Context) {
            try {
                createChannel(context)
            } catch (error: Exception) {
                Log.e(TAG, "Не удалось создать канал уведомлений", error)
            }
        }

        private fun createChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.channel_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            manager.createNotificationChannel(channel)
        }

        fun start(context: Context, address: String? = null, name: String? = null) {
            val intent = Intent(context, TelemetryService::class.java)
            if (!address.isNullOrBlank()) {
                intent.putExtra(EXTRA_ADDRESS, address)
                intent.putExtra(EXTRA_NAME, name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun requestVehicles(context: Context) {
            val intent = Intent(context, TelemetryService::class.java).setAction(ACTION_VEHICLES)
            ContextCompat.startForegroundService(context, intent)
        }

        fun selectVehicle(context: Context, id: String) {
            val intent = Intent(context, TelemetryService::class.java)
                .setAction(ACTION_SELECT)
                .putExtra(EXTRA_VEHICLE, id)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
