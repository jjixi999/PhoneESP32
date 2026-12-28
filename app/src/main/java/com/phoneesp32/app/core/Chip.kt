package com.phoneesp32.app.core

/** ESP32 family facts used by validation and flashing. */
enum class Chip(
    val id: String, val label: String, val imageId: Int, val bootloaderOffset: Int,
    val ble: Boolean, val classic: Boolean, val spiBase: Long
) {
    ESP32("esp32", "ESP32", 0, 0x1000, true, true, 0x3ff42000),
    S2("esp32s2", "ESP32-S2", 2, 0x1000, false, false, 0x3f402000),
    S3("esp32s3", "ESP32-S3", 9, 0x0, true, false, 0x60002000),
    C3("esp32c3", "ESP32-C3", 5, 0x0, true, false, 0x60002000),
    C6("esp32c6", "ESP32-C6", 13, 0x0, true, false, 0x60003000);

    companion object {
        fun fromId(s: String?): Chip? {
            val n = s?.lowercase()?.replace("-", "")?.trim() ?: return null
            return entries.firstOrNull { it.id == n }
        }
        fun fromImageId(i: Int) = entries.firstOrNull { it.imageId == i }
        /** Value of register 0x40001000 in the ROM of each chip. */
        fun fromMagic(m: Long): Chip? = when (m) {
            0x00f01d83L -> ESP32
            0x000007c6L -> S2
            0x00000009L -> S3
            0x6921506fL, 0x1b31506fL, 0x4881606fL, 0x4361606fL -> C3
            0x2ce0806fL -> C6
            else -> null
        }
    }
}

enum class Workflow(val id: String, val title: String) {
    USB("usb", "USB OTG"), WIFI("wifi", "Wi-Fi"), BLUETOOTH("bluetooth", "Bluetooth")
}

class FirmwareException(message: String) : Exception(message)

fun fail(message: String): Nothing = throw FirmwareException(message)

fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }
fun sha256(data: ByteArray): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(data)
fun md5(data: ByteArray): ByteArray = java.security.MessageDigest.getInstance("MD5").digest(data)

fun hmac(key: String, message: String): ByteArray {
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(key.toByteArray(), "HmacSHA256"))
    return mac.doFinal(message.toByteArray())
}

fun ByteArray.u16(at: Int) = (this[at].toInt() and 0xff) or ((this[at + 1].toInt() and 0xff) shl 8)
fun ByteArray.u32(at: Int): Long = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
fun le32(vararg values: Long): ByteArray = ByteArray(values.size * 4) { (values[it / 4] shr (8 * (it % 4))).toByte() }
