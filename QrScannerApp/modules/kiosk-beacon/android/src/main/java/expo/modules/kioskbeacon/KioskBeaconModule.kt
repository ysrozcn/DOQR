package expo.modules.kioskbeacon

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import expo.modules.kotlin.Promise
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition

// Android'in yanıtı bu sürede gelmezse yayın bozuk sayılır; dilimden (5 sn) kısa olmalı ki sonraki dilimde yeniden kurulabilsin.
private const val RESPONSE_TIMEOUT_MS = 3000L

// Kiosk tableti, o dilimin BLE jetonunu (8 bayt) kiosk servis kimliği altında "service data" olarak yayınlar.
// Öğrenci telefonu bu yayını duyarak kioskun yanında olduğunu kanıtlar.
// Yayın bir kez başlatılır, her dilimde yalnızca içindeki jeton değişir: her dilimde durdurup başlatmak saatler sonra
// tabletin yayınını bozuyordu (eski jeton havada kalıyor veya yayın susuyordu).
// Durum yalnızca ana iş parçacığında değişir (işlevler MAIN kuyruğunda, Android geri çağrıları ana döngüde çalışır).
class KioskBeaconModule : Module() {
  private val handler = Handler(Looper.getMainLooper())
  private val onTimeout = Runnable { fail("ADVERTISE_TIMEOUT") }
  private var advertiser: BluetoothLeAdvertiser? = null
  private var callback: AdvertisingSetCallback? = null
  private var advertisingSet: AdvertisingSet? = null
  private var pending: Promise? = null

  @Volatile
  private var lastError: String? = null

  override fun definition() = ModuleDefinition {
    Name("KioskBeacon")

    Function("isSupported") {
      // Yayını durdurmadan güncelleme (AdvertisingSet) Android 8 ile geldi.
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && findAdvertiser() != null
    }

    Function("getLastError") {
      lastError
    }

    // Jeton gerçekten yayına girince (Android onaylayınca) sonuçlanır.
    AsyncFunction("startAdvertising") { serviceUuid: String, tokenHex: String, promise: Promise ->
      advertise(serviceUuid, tokenHex, promise)
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("stopAdvertising") {
      stop()
    }.runOnQueue(Queues.MAIN)

    // Arka planda JS saati durur, jeton yenilenmez: eski jetonu yaymaktansa yayın kapatılır. Öne gelince sonraki dilimde yeniden başlar.
    OnActivityEntersBackground {
      stop()
    }

    OnDestroy {
      stop()
    }
  }

  private fun findAdvertiser(): BluetoothLeAdvertiser? {
    val ctx = appContext.reactContext ?: return null
    val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
    val adapter = manager.adapter ?: return null
    if (!adapter.isEnabled) return null
    return adapter.bluetoothLeAdvertiser
  }

  @SuppressLint("MissingPermission", "NewApi")
  private fun advertise(serviceUuid: String, tokenHex: String, promise: Promise) {
    val data = AdvertiseData.Builder()
      .setIncludeDeviceName(false)
      .setIncludeTxPowerLevel(false)
      .addServiceData(ParcelUuid.fromString(serviceUuid), hexToBytes(tokenHex))
      .build()

    try {
      val set = advertisingSet
      if (set != null) set.setAdvertisingData(data)
      // İlk başlatma hâlâ sürüyorsa ikinci yayın açılmaz; bu jeton sonraki dilimde güncellenir (sunucu ±1 dilimi kabul eder).
      else if (callback == null) begin(data)
    } catch (e: Exception) {
      stop() // bozuk yayın elde tutulmaz; sonraki dilim baştan kurar
      lastError = e.javaClass.simpleName
      throw e
    }

    // Buradan önce hata fırlarsa promise'i Expo reddeder; iki kez sonuçlanmaması için en son saklanır.
    pending?.reject(BeaconException("Yerine yeni jeton geldi."))
    pending = promise
    handler.removeCallbacks(onTimeout)
    handler.postDelayed(onTimeout, RESPONSE_TIMEOUT_MS)
  }

  @SuppressLint("MissingPermission", "NewApi")
  private fun begin(data: AdvertiseData) {
    val adv = findAdvertiser() ?: throw BeaconException("Bluetooth kapalı veya bu cihaz BLE yayını desteklemiyor.")
    val parameters = AdvertisingSetParameters.Builder()
      .setLegacyMode(true)
      .setConnectable(false)
      .setScannable(true)
      .setInterval(AdvertisingSetParameters.INTERVAL_LOW)
      .setTxPowerLevel(AdvertisingSetParameters.TX_POWER_MEDIUM)
      .build()

    val cb = object : AdvertisingSetCallback() {
      override fun onAdvertisingSetStarted(set: AdvertisingSet?, txPower: Int, status: Int) {
        if (callback !== this) return
        advertisingSet = set
        onResult(status)
      }

      override fun onAdvertisingDataSet(set: AdvertisingSet?, status: Int) {
        if (callback === this) onResult(status)
      }
    }
    adv.startAdvertisingSet(parameters, data, null, null, null, cb)
    advertiser = adv
    callback = cb
  }

  private fun onResult(status: Int) {
    if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS) settle(null) else fail("ADVERTISE_FAILED_$status")
  }

  // Bozulan yayın kapatılır; sonraki dilimdeki çağrı yayını baştan kurar.
  private fun fail(error: String) {
    stop()
    settle(error)
  }

  private fun settle(error: String?) {
    handler.removeCallbacks(onTimeout)
    lastError = error
    val promise = pending
    pending = null
    if (error == null) promise?.resolve(true) else promise?.reject(BeaconException(error))
  }

  @SuppressLint("MissingPermission", "NewApi")
  private fun stop() {
    handler.removeCallbacks(onTimeout)
    val cb = callback ?: return
    callback = null
    advertisingSet = null
    try {
      advertiser?.stopAdvertisingSet(cb)
    } catch (_: Exception) {
      // Bluetooth kapalıysa sistem yayını zaten kaldırmıştır; Android geri çağrısından fırlayan hata uygulamayı kapatırdı.
    }
  }

  private fun hexToBytes(hex: String): ByteArray {
    require(hex.length % 2 == 0) { "Geçersiz jeton" }
    return ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
  }
}

class BeaconException(message: String) : CodedException(message)
