package com.phonekey.app.net

import com.phonekey.app.protocol.Protocol
import org.json.JSONArray
import org.json.JSONObject

/** A PC the user paired with: how to recognise it, and what proves this phone to it. */
data class PairedPc(
    /** Hex SHA-256 of the PC's certificate. */
    val fingerprint: String,
    val deviceId: String,
    val token: String,
    val hostName: String,
    val lastIp: String = "",
    val lastPort: Int = Protocol.DEFAULT_TCP_PORT
) {
    val pcId: String get() = fingerprint.take(PC_ID_LEN)

    /** Never contains the token, so it cannot end up in a log by accident. */
    override fun toString(): String = "PairedPc($hostName, $pcId)"

    companion object {
        private const val PC_ID_LEN = 16

        fun listToJson(pcs: List<PairedPc>): String {
            val arr = JSONArray()
            for (pc in pcs) {
                arr.put(
                    JSONObject()
                        .put("fingerprint", pc.fingerprint)
                        .put("device_id", pc.deviceId)
                        .put("token", pc.token)
                        .put("host_name", pc.hostName)
                        .put("last_ip", pc.lastIp)
                        .put("last_port", pc.lastPort)
                )
            }
            return arr.toString()
        }

        fun listFromJson(raw: String?): List<PairedPc> {
            if (raw.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(raw)
                List(arr.length()) { i ->
                    val json = arr.getJSONObject(i)
                    PairedPc(
                        fingerprint = json.getString("fingerprint"),
                        deviceId = json.getString("device_id"),
                        token = json.getString("token"),
                        hostName = json.optString("host_name"),
                        lastIp = json.optString("last_ip"),
                        lastPort = json.optInt("last_port", Protocol.DEFAULT_TCP_PORT)
                    )
                }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
