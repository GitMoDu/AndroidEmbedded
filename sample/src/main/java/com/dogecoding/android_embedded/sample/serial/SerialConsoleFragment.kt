package com.dogecoding.android_embedded.sample.serial

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.serial.SerialInterface
import com.dogecoding.android_embedded.inertia.drivers.hardware_interface.serial.SerialListener
import com.dogecoding.android_embedded.sample.R
import com.dogecoding.android_embedded.sample.applySystemBarInsets
import com.dogecoding.android_embedded.sample.databinding.FragmentSerialConsoleBinding
import com.dogecoding.android_embedded.sample.navigateBack
import com.dogecoding.android_embedded.sample.smokesignals.optical.OpticalBurstEncoder
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.BleConnectDialog
import com.dogecoding.android_embedded.serial.interfaces.ble_serial.BleSerialViewModel
import com.dogecoding.android_embedded.serial.interfaces.usb_serial.SerialDevice
import com.dogecoding.android_embedded.serial.interfaces.usb_serial.UsbSerial
import com.dogecoding.android_embedded.serial.interfaces.usb_serial.UsbSerialViewModel
import com.dogecoding.android_embedded.serial.view.SerialDebugViewModel
import com.dogecoding.android_embedded.uart_interface.UartMessenger
import com.dogecoding.android_embedded.uart_interface.model.UartMessengerListener
import java.util.Locale

/**
 * Unified Serial & COBS UART Console supporting:
 * 1. **In-App Loopback** ([LoopbackSerialInterface]) — test raw serial and COBS + Fletcher-16
 *    framing with zero hardware attached.
 * 2. **USB OTG Serial** ([UsbSerialViewModel] / [UsbSerial]).
 * 3. **BLE UART Serial** ([BleSerialViewModel] + [BleConnectDialog], NUS & Vollgo6328 profiles).
 *
 * Embeds the library's [com.dogecoding.android_embedded.serial.view.SerialDebugView] alongside
 * an interactive [UartMessenger] framed packet bench.
 */
@OptIn(ExperimentalUnsignedTypes::class)
class SerialConsoleFragment : Fragment() {

    private enum class TransportMode { LOOPBACK, USB, BLE }

    private var _binding: FragmentSerialConsoleBinding? = null
    private val binding get() = _binding!!

    private val serialDebugViewModel: SerialDebugViewModel by viewModels()
    private val usbViewModel: UsbSerialViewModel by viewModels()
    private val bleViewModel: BleSerialViewModel by viewModels()

    private var currentMode: TransportMode = TransportMode.LOOPBACK
    private var activeSerial: SerialInterface? = null
    private var uartMessenger: UartMessenger? = null
    private var usbDirectSerial: UsbSerial? = null
    private var selectedBaudRate: Int = 115200
    private var latestUsbDevice: SerialDevice? = null

    private val uartKey = ubyteArrayOf(0xA5u, 0x5Au, 0x3Cu, 0xC3u)
    private val wireCapture = ArrayList<Byte>()

    private val multiplexingListener = object : SerialListener {
        override fun onConnected() {
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                serialDebugViewModel.onConnected()
                uartMessenger?.onConnected()
                updateConnectionBadge(connected = true)
            }
        }

        override fun onDisconnected() {
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                serialDebugViewModel.onDisconnected()
                uartMessenger?.onDisconnected()
                updateConnectionBadge(connected = false)
            }
        }

        override fun onNewData(data: UByteArray) {
            serialDebugViewModel.onNewData(data)
            uartMessenger?.onNewData(data)
        }

        override fun onRunError(e: Exception) {
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                serialDebugViewModel.onRunError(e)
                uartMessenger?.onRunError(e)
            }
        }
    }

    private val messengerListener = object : UartMessengerListener {
        override fun onMessageReceived(header: UByte, payload: UByteArray?) {
            val bytes = payload?.toByteArray() ?: ByteArray(0)
            val hex = OpticalBurstEncoder.formatHex(bytes)
            val ascii = bytes.map { b ->
                val c = b.toInt() and 0xFF
                if (c in 32..126) c.toChar() else '.'
            }.joinToString("")
            activity?.runOnUiThread {
                val currentBinding = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                currentBinding.cobsRxText.text = String.format(
                    Locale.US,
                    "RX Framed OK • Header 0x%02X • %d B\nHex: %s\nASCII: %s",
                    header.toInt() and 0xFF,
                    bytes.size,
                    hex.ifEmpty { "(empty)" },
                    ascii.ifEmpty { "(empty)" },
                )
                currentBinding.cobsRxText.setTextColor(
                    ContextCompat.getColor(ctx, R.color.sample_accent_ok),
                )
            }
        }

        override fun onUartStateChange(uartConnected: Boolean) {
            activity?.runOnUiThread {
                if (_binding == null) return@runOnUiThread
                updateConnectionBadge(uartConnected)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSerialConsoleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rootLayout.applySystemBarInsets(includeIme = true)

        binding.serialDebugView.bindViewModel(serialDebugViewModel)

        setupTransportControls()
        setupUartControls()
        observeUsbAndBle()
        attachLoopback()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        detachActiveSerial()
        _binding = null
    }

    private fun setupTransportControls() {
        binding.backButton.setOnClickListener { navigateBack() }

        binding.transportToggle.check(R.id.transportLoopbackButton)
        binding.transportToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            when (checkedId) {
                R.id.transportLoopbackButton -> {
                    currentMode = TransportMode.LOOPBACK
                    updateTransportPanels()
                    attachLoopback()
                }
                R.id.transportUsbButton -> {
                    currentMode = TransportMode.USB
                    detachActiveSerial()
                    updateTransportPanels()
                    usbViewModel.discoverDevices()
                }
                R.id.transportBleButton -> {
                    currentMode = TransportMode.BLE
                    detachActiveSerial()
                    updateTransportPanels()
                }
            }
        }

        binding.baudToggle.check(R.id.baud115200Button)
        binding.baudToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            selectedBaudRate = when (checkedId) {
                R.id.baud9600Button -> 9600
                R.id.baud115200Button -> 115200
                R.id.baud230400Button -> 230400
                R.id.baud921600Button -> 921600
                else -> 115200
            }
        }

        binding.usbScanButton.setOnClickListener { usbViewModel.discoverDevices() }
        binding.usbConnectButton.setOnClickListener {
            if (usbDirectSerial?.isConnected() == true) {
                detachActiveSerial()
            } else {
                connectUsbSerial()
            }
        }

        binding.bleScanButton.setOnClickListener {
            val dialog = BleConnectDialog.newInstance(
                scanOnShow = true,
                onDeviceSelected = { device, remember ->
                    val bleSerial = bleViewModel.connect(device, remember)
                    attachSerial(bleSerial)
                },
            )
            dialog.show(childFragmentManager, "BleConnectDialog")
        }
        binding.bleDisconnectButton.setOnClickListener {
            bleViewModel.disconnect()
            detachActiveSerial()
        }

        updateTransportPanels()
    }

    private fun setupUartControls() {
        binding.cobsHeaderInput.setText("42")
        binding.cobsPayloadInput.setText("00 11 00 FF 48 69")

        binding.sendCobsButton.setOnClickListener {
            val messenger = uartMessenger
            if (messenger == null || !messenger.isConnected()) {
                Toast.makeText(requireContext(), R.string.serial_not_connected, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val headerStr = binding.cobsHeaderInput.text?.toString()?.trim().orEmpty()
            val headerVal = headerStr.removePrefix("0x").removePrefix("0X").toIntOrNull(16)
            if (headerVal == null || headerVal !in 0..255) {
                Toast.makeText(requireContext(), R.string.serial_invalid_header, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val rawInput = binding.cobsPayloadInput.text?.toString().orEmpty()
            val payloadBytes = if (binding.cobsHexSwitch.isChecked) {
                OpticalBurstEncoder.parseHexBytes(rawInput) ?: run {
                    Toast.makeText(requireContext(), R.string.serial_invalid_hex, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
            } else {
                rawInput.toByteArray(Charsets.UTF_8)
            }

            synchronized(wireCapture) { wireCapture.clear() }
            val sent = messenger.sendMessage(
                header = headerVal.toUByte(),
                payload = if (payloadBytes.isEmpty()) null else payloadBytes.toUByteArray(),
            )
            if (sent) {
                val wireSnapshot = synchronized(wireCapture) { wireCapture.toByteArray() }
                if (wireSnapshot.isNotEmpty()) {
                    binding.cobsWireText.text = String.format(
                        Locale.US,
                        "Wire COBS (%d B): %s",
                        wireSnapshot.size,
                        OpticalBurstEncoder.formatHex(wireSnapshot),
                    )
                }
            } else {
                Toast.makeText(requireContext(), R.string.serial_send_failed, Toast.LENGTH_SHORT).show()
            }
        }

        binding.sendRawButton.setOnClickListener {
            val serial = activeSerial
            if (serial == null || !serial.isConnected()) {
                Toast.makeText(requireContext(), R.string.serial_not_connected, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val text = binding.rawSendInput.text?.toString().orEmpty()
            if (text.isEmpty()) return@setOnClickListener
            val bytes = text.toByteArray(Charsets.UTF_8)
            serial.serialWrite(bytes.toUByteArray(), bytes.size)
            binding.serialDebugView.logData(bytes, isRx = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun observeUsbAndBle() {
        usbViewModel.discoveredDevices.observe(viewLifecycleOwner) { devices ->
            val currentBinding = _binding ?: return@observe
            latestUsbDevice = devices.firstOrNull()
            currentBinding.usbDeviceStatusText.text = if (devices.isEmpty()) {
                getString(R.string.serial_usb_none)
            } else {
                devices.joinToString("\n") { d ->
                    String.format(
                        Locale.US,
                        "• %s (VID 0x%04X PID 0x%04X, port %d)",
                        d.device.productName ?: d.device.deviceName,
                        d.device.vendorId,
                        d.device.productId,
                        d.port,
                    )
                }
            }
            currentBinding.usbConnectButton.isEnabled =
                devices.isNotEmpty() || usbDirectSerial?.isConnected() == true
        }

        bleViewModel.connectedDevice.observe(viewLifecycleOwner) { device ->
            val rssi = bleViewModel.rssi.value
            updateBleStatusText(device?.name, device?.address, rssi)
        }
        bleViewModel.rssi.observe(viewLifecycleOwner) { rssi ->
            val device = bleViewModel.connectedDevice.value
            updateBleStatusText(device?.name, device?.address, rssi)
        }
        bleViewModel.connectionState.observe(viewLifecycleOwner) { state ->
            _binding?.bleDisconnectButton?.isEnabled =
                state != BleSerialViewModel.ConnectionState.DISCONNECTED
        }
    }

    private fun updateBleStatusText(name: String?, address: String?, rssi: Int?) {
        val currentBinding = _binding ?: return
        currentBinding.bleDeviceStatusText.text = if (address == null) {
            getString(R.string.serial_ble_none)
        } else {
            val rssiStr = if (rssi != null) " • $rssi dBm" else ""
            "BLE: ${name ?: "Unnamed"} [$address]$rssiStr"
        }
    }

    private fun updateTransportPanels() {
        binding.usbPanel.visibility = if (currentMode == TransportMode.USB) View.VISIBLE else View.GONE
        binding.blePanel.visibility = if (currentMode == TransportMode.BLE) View.VISIBLE else View.GONE
        binding.loopbackHintText.visibility = if (currentMode == TransportMode.LOOPBACK) View.VISIBLE else View.GONE
    }

    private fun attachLoopback() {
        detachActiveSerial()
        val loopback = LoopbackSerialInterface { written ->
            synchronized(wireCapture) {
                for (b in written) wireCapture.add(b)
            }
        }
        attachSerial(loopback)
        binding.serialDebugView.logMessage("Loopback serial connected (virtual wire)")
    }

    private fun connectUsbSerial() {
        if (latestUsbDevice == null) {
            Toast.makeText(requireContext(), R.string.serial_usb_none, Toast.LENGTH_SHORT).show()
            return
        }
        detachActiveSerial()
        val usb = UsbSerial(selectedBaudRate)
        usbDirectSerial = usb
        attachSerial(usb)
    }

    private fun attachSerial(serial: SerialInterface) {
        activeSerial = serial
        serialDebugViewModel.setSerialInterface(serial)
        val messenger = UartMessenger(serialInterface = serial, key = uartKey)
        messenger.receiveListener = messengerListener
        uartMessenger = messenger
        serial.connect(requireContext(), multiplexingListener)
        updateConnectionBadge(serial.isConnected())
    }

    private fun detachActiveSerial() {
        activeSerial?.removeListener(multiplexingListener)
        activeSerial?.disconnect()
        activeSerial = null
        usbDirectSerial = null
        uartMessenger?.receiveListener = null
        uartMessenger = null
        serialDebugViewModel.setSerialInterface(null)
        updateConnectionBadge(connected = false)
    }

    private fun updateConnectionBadge(connected: Boolean) {
        val currentBinding = _binding ?: return
        val ctx = context ?: return
        val label = when {
            connected -> when (currentMode) {
                TransportMode.LOOPBACK -> "LOOPBACK ON"
                TransportMode.USB -> "USB $selectedBaudRate"
                TransportMode.BLE -> "BLE READY"
            }
            else -> "DISCONNECTED"
        }
        currentBinding.connectionBadge.text = label
        currentBinding.connectionBadge.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (connected) R.color.sample_accent_ok else R.color.sample_accent_warn,
            ),
        )
        currentBinding.usbConnectButton.text = getString(
            if (usbDirectSerial?.isConnected() == true) R.string.serial_disconnect else R.string.serial_connect_usb,
        )
    }
}
