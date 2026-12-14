package io.github.iamr0s.carvex.sessioncore

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 系统已配对的蓝牙设备 —— 首页第二段的数据源。
 *
 * 「已配对」不等于「本应用连过」：用户可能在系统设置里配对过车机，却从没用本应用连过。
 * 所以它与 [DeviceHistory] 是两套数据，首页按 [DeviceHistory.partition] 去重后分别展示。
 */
object BondedDevices {
    /** 权限是否就绪。API 31+ 需要 BLUETOOTH_CONNECT，以下用旧权限（安装即授）。 */
    fun permissionGranted(context: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
            // 用框架 API 而不是 ContextCompat：本模块不依赖 androidx.core，
            // 为了一个权限查询引入整个 core-ktx 不值得。
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        else true

    fun scanPermissionGranted(context: Context): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S)
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        else context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    fun bluetoothEnabled(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(BluetoothManager::class.java) ?: return@runCatching false
        manager.adapter?.isEnabled == true
    }.getOrDefault(false)

    /**
     * 已配对设备列表。
     *
     * 返回 [Device] 而不是裸 Pair：首页要按设备类别选图标，把耳机/音箱都画成一台车
     * 是实测出来的错误观感（用户看到自己的蓝牙耳机被当成车机）。
     *
     * 任何一步不可用都返回空列表而不抛异常：首页在权限缺失/蓝牙关闭时应显示
     * "空列表 + 一句说明"，而不是崩溃或白屏。地址为空的条目直接丢弃 —— 没有地址无法连接。
     */
    fun list(context: Context): List<Device> {
        if (!permissionGranted(context)) return emptyList()
        return runCatching {
            val manager = context.getSystemService(BluetoothManager::class.java) ?: return@runCatching emptyList()
            val adapter: BluetoothAdapter = manager.adapter ?: return@runCatching emptyList()
            if (!adapter.isEnabled) return@runCatching emptyList()
            // getBondedDevices 在 API 31+ 上由 BLUETOOTH_CONNECT 把关，上面已检查。
            adapter.bondedDevices.orEmpty()
                .mapNotNull { device ->
                    // 地址统一 uppercase：它会被写进 options.target，而
                    // checkBluetoothAddress 大小写敏感（平台源码只认 A~F）。
                    // 系统返回的已配对地址通常已经是大写，但这里不能"通常"——
                    // 一旦某个 ROM 返回小写，就会复现"选好车机却说请先选择车机"的怪事。
                    val address = device.address?.takeIf { it.isNotBlank() }
                        ?.uppercase() ?: return@mapNotNull null
                    // 名字可能为空（少数车机不广播名称）；用地址兜底，避免列表出现空行。
                    val name = device.name?.takeIf { it.isNotBlank() } ?: address
                    Device(name, address, kind(device), device.bondState)
                }
                // 车机排在耳机/音箱前面：这一屏的目的是连车，不是管理音频配件。
                .sortedWith(compareBy({ if (it.kind == Kind.CAR) 0 else 1 }, { it.name.lowercase() }))
        }.getOrDefault(emptyList())
    }

    /**
     * Classic Bluetooth discovery plus the already-bonded cache. The platform owns SSP,
     * PIN entry and confirmation; this application only initiates createBond.
     */
    @android.annotation.SuppressLint("MissingPermission")
    fun discover(context: Context, timeoutMs: Long = 8_000L): List<Device> {
        if (!permissionGranted(context) || !scanPermissionGranted(context)) return list(context)
        val adapter = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter
        }.getOrNull()?.takeIf { it.isEnabled } ?: return emptyList()
        val found = java.util.concurrent.ConcurrentHashMap<String, Device>()
        list(context).forEach { found[it.address] = it }
        val done = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = if (Build.VERSION.SDK_INT >= 33)
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        else @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        if (device != null) {
                            val address = device.address?.uppercase()?.takeIf { it.isNotBlank() } ?: return
                            val name = device.name?.takeIf { it.isNotBlank() } ?: address
                            found[address] = Device(
                                name, address, kind(device), device.bondState,
                                intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                                    .takeUnless { it == Short.MIN_VALUE }?.toInt(),
                            )
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> done.countDown()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
        }.getOrNull() ?: return found.values.toList()
        return try {
            runCatching { adapter.cancelDiscovery() }
            if (adapter.startDiscovery()) done.await(timeoutMs, TimeUnit.MILLISECONDS)
            found.values.sortedWith(
                compareByDescending<Device> { it.bondState == BluetoothDevice.BOND_BONDED }
                    .thenByDescending { it.rssi ?: Int.MIN_VALUE }
                    .thenBy { it.name.lowercase() },
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            found.values.toList()
        } finally {
            runCatching { adapter.cancelDiscovery() }
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /** Blocks on the system bond state machine. It never dismisses or fabricates SSP UI. */
    @android.annotation.SuppressLint("MissingPermission")
    fun pair(context: Context, address: String, timeoutMs: Long = 60_000L,
             onState:(Int)->Unit = {}): Device {
        if (!permissionGranted(context)) throw SecurityException("BLUETOOTH_CONNECT permission missing")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw IOException("Bluetooth unavailable")
        if (!adapter.isEnabled) throw IOException("Bluetooth is disabled")
        val device = adapter.getRemoteDevice(address.uppercase())
        onState(device.bondState)
        if (device.bondState == BluetoothDevice.BOND_BONDED) return snapshot(device)
        val done = CountDownLatch(1)
        var outcome = device.bondState
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val changed = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                else @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (changed?.address != address.uppercase()) return
                outcome = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, changed.bondState)
                onState(outcome)
                if (outcome == BluetoothDevice.BOND_BONDED || outcome == BluetoothDevice.BOND_NONE) done.countDown()
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= 33)
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter)
        }.getOrNull() ?: throw IOException("Unable to observe Bluetooth bond state")
        return try {
            if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond())
                throw IOException("Bluetooth pairing request was rejected by the platform")
            if (!done.await(timeoutMs, TimeUnit.MILLISECONDS))
                throw IOException("Bluetooth pairing timed out; confirm the system pairing prompt")
            if (outcome != BluetoothDevice.BOND_BONDED || device.bondState != BluetoothDevice.BOND_BONDED)
                throw IOException("Bluetooth pairing was rejected or cancelled")
            snapshot(device)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Bluetooth pairing interrupted", e)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /** Public Android SDK has no app-level unbond operation. Open the system UI where
     *  the user can remove the bond instead of using hidden APIs or claiming success. */
    fun openBluetoothSettings(context: Context): Boolean = runCatching {
        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    @android.annotation.SuppressLint("MissingPermission")
    private fun snapshot(device: BluetoothDevice): Device {
        val address = device.address.uppercase()
        return Device(device.name?.takeIf { it.isNotBlank() } ?: address, address, kind(device), device.bondState)
    }

    enum class Kind { CAR, AUDIO, PHONE, OTHER }

    data class Device(
        val name: String,
        val address: String,
        val kind: Kind,
        val bondState: Int = BluetoothDevice.BOND_NONE,
        val rssi: Int? = null,
    ) {
        val bonded: Boolean get() = bondState == BluetoothDevice.BOND_BONDED
    }

    /**
     * 从 BluetoothClass 判断类别。
     *
     * 注意 BluetoothClass 经常是 0（很多车机不填），所以**默认按 CAR 处理**：
     * 宁可把未知设备当车机（用户点一下就知道），也好过把真车机画成耳机。
     * 只有明确报告为音频/手机/电脑的，才换图标。
     */
    private fun kind(device: BluetoothDevice): Kind = runCatching {
        val cls = device.bluetoothClass ?: return@runCatching Kind.CAR
        when (cls.majorDeviceClass) {
            BluetoothClass.Device.Major.AUDIO_VIDEO -> Kind.AUDIO
            BluetoothClass.Device.Major.PHONE -> Kind.PHONE
            BluetoothClass.Device.Major.COMPUTER -> Kind.OTHER
            // PERIPHERAL 里同时包含键盘鼠标与车机套件，无法细分，按 CAR 处理更安全。
            else -> Kind.CAR
        }
    }.getOrDefault(Kind.CAR)
}
