package com.qcby.vehiclecontrol

import dev.vehiclebridge.byd.protocol.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** Account protocol and WBSK implementation are from byd-android, under its MIT license. */
object LocalAccount {
    const val COMMAND_SUCCESS = "操作成功"

    class UpstreamException(val code: String?, val sessionExpired: Boolean, message: String) : IOException(message)

    private val lock = Any()

    private fun post(path: String, request: String): JSONObject {
        val connection = URL(CnProtocol.BASE_URL + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Connection", "close")
            connection.setRequestProperty("User-Agent", "okhttp/4.12.0")
            connection.setRequestProperty("version", CnProtocol.INNER_VERSION)
            connection.setRequestProperty("platform", "ANDROID")
            connection.setRequestProperty("BrandFlag", "dynasty")
            val body = WireJson.encode(linkedMapOf("request" to Wbsk.encrypt(request))).toByteArray()
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode !in 200..299) throw IOException("比亚迪服务返回 HTTP ${connection.responseCode}")
            val response = connection.inputStream.use { stream ->
                val bytes = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > 4_000_000) throw IOException("比亚迪服务响应过大")
                    bytes.write(buffer, 0, count)
                }
                bytes.toString("UTF-8")
            }
            return JSONObject(Wbsk.decrypt(JSONObject(response).getString("response")))
        } catch (error: IOException) {
            if (error.message?.startsWith("比亚迪服务") == true) throw error
            throw IOException(if (path == "/control/rc/remoteControl")
                "控制请求连接中断，执行结果未知，请核对车辆状态"
                else "比亚迪服务连接中断或超时，请稍后重试", error)
        } finally {
            connection.disconnect()
        }
    }

    private fun readStatus(path: String, request: () -> String): JSONObject {
        try {
            return post(path, request())
        } catch (_: IOException) {
            Thread.sleep(600)
            return post(path, request())
        }
    }

    private fun protocol(config: AccountConfig) = CnProtocol(config)

    private fun <T> stage(name: String, block: () -> T): T = try {
        block()
    } catch (error: ApiFailure) {
        throw ApiFailure(error.code, "$name：${error.label}")
    } catch (error: IOException) {
        throw IOException("$name：${error.message}", error)
    }

    private fun <T> attempt(block: () -> T): T = try {
        block()
    } catch (error: ApiFailure) {
        val message = if (error.sessionExpired) "登录已失效，请重新登录" else error.label
        throw UpstreamException(error.code, error.sessionExpired, message + (error.code?.let { "（代码 $it）" } ?: ""))
    } catch (error: IOException) {
        throw error
    } catch (_: Exception) {
        throw IOException("比亚迪响应处理失败，请检查登录信息和网络")
    }

    @JvmStatic
    @Throws(IOException::class)
    fun login(username: String, password: String, authorizedAccount: Boolean): String = attempt {
        val config = AccountConfig(username.trim(), password)
        val protocol = protocol(config)
        val session = protocol.loginResponse(post("/app/auth/login", protocol.loginRequest()))
        val vehicles = protocol.vehiclesResponse(post("/app/auth/getAllListByUserId", protocol.listRequest(session)), session)
        if (vehicles.isEmpty()) throw IOException("账号下没有可用车辆")
        JSONObject().put("username", config.username).put("password", config.password)
            .put("authorizedAccount", authorizedAccount)
            .put("imei", config.imeiMd5).put("userId", session.userId).put("superId", session.superId)
            .put("signToken", session.signToken).put("encryToken", session.encryToken)
            .put("createdAt", session.createdAt).put("revision", UUID.randomUUID().toString())
            .put("vehicles", JSONArray().apply {
                vehicles.forEach { put(JSONObject().put("vin", it.vin).put("autoAlias", it.name)
                    .put("modelName", it.model).put("autoPlate", it.plate)
                    .put("shared", it.shared || authorizedAccount)
                    .put("empowerType", if (it.shared || authorizedAccount) -1 else 0)) }
            }).toString()
    }

    private class Account(val record: JSONObject) {
        val config = AccountConfig(record.getString("username"), record.getString("password"),
            imeiMd5 = record.getString("imei"))
        val session = Session(record.getString("userId"), record.optString("superId").takeIf { it.isNotBlank() && it != "null" },
            record.getString("signToken"), record.getString("encryToken"), record.getLong("createdAt"))
        val vehicle = Vehicle.fromJson(record.getJSONObject("vehicle").also {
            if (record.optBoolean("authorizedAccount", false)) it.put("shared", true)
        }) ?: throw IOException("请先选择车辆")
        val protocol = protocol(config)
        val responseSecrets get() = listOf(session.userId, session.superId ?: "", session.signToken,
            session.encryToken, vehicle.vin, record.optString("pin"),
            CnCrypto.md5Upper(record.optString("pin")))
    }

    @JvmStatic
    @Throws(IOException::class)
    fun select(record: String, index: Int, pin: String): String = attempt {
        if (!Regex("[0-9]{6}").matches(pin)) throw IOException("操作 PIN 须为六位数字")
        val saved = JSONObject(record)
        saved.put("vehicle", saved.getJSONArray("vehicles").getJSONObject(index)).put("pin", pin)
        val account = Account(saved)
        stage("操作 PIN 校验") {
            account.protocol.controlAcknowledgement(post("/vehicle/vehicleswitch/verifyControlPassword",
                account.protocol.verifyPinRequest(account.session, account.vehicle, pin)),
                sensitiveValues = account.responseSecrets)
        }
        saved.toString()
    }

    @JvmStatic
    @Throws(IOException::class)
    fun selectedVehicleAvailable(record: String): Boolean = attempt {
        val account = Account(JSONObject(record))
        val protocol = account.protocol
        val response = post("/app/auth/getAllListByUserId", protocol.listRequest(account.session))
        protocol.vehiclesResponse(response, account.session).any { it.vin.equals(account.vehicle.vin, ignoreCase = true) }
    }

    @JvmStatic
    @Throws(IOException::class)
    fun status(record: String): String = synchronized(lock) { attempt {
        val account = Account(JSONObject(record))
        val protocol = account.protocol
        var data = protocol.statusResponse(readStatus("/vehicleInfo/vehicle/vehicleRealTimeRequest") {
            protocol.telemetryRequest(account.session, account.vehicle)
        }, account.session)
        val serial = data.optString("requestSerial").takeIf { Regex("[A-Za-z0-9_-]{1,100}").matches(it) && it != "null" }
        fun valid(): Boolean {
            val report = data.optJSONObject("vehicleInfo") ?: data
            return report.optLong("time", 0) > 0 && VehicleStatus.from(data).hasData()
        }
        if (!valid() && serial != null) {
            for (index in 0 until 3) {
                Thread.sleep(1200)
                val next = protocol.statusResponse(readStatus("/vehicleInfo/vehicle/vehicleRealTimeResult") {
                    protocol.telemetryRequest(account.session, account.vehicle, serial)
                }, account.session)
                val returnedSerial = next.optString("requestSerial")
                if (returnedSerial.isNotBlank() && returnedSerial != serial) throw IOException("车况查询编号不一致")
                data = next
                if (valid()) break
            }
        }
        if (!valid()) throw IOException("暂无有效车况，等待车辆上报后刷新")
        data.toString()
    } }

    @JvmStatic
    @Throws(IOException::class)
    fun command(record: String, id: String): String = synchronized(lock) { attempt {
        val action = when (id) {
            "jscm" -> DoorAction.UNLOCK
            "sdcm" -> DoorAction.LOCK
            "ktgb" -> DoorAction.SHUTDOWN
            else -> throw IOException("未支持的车辆操作")
        }
        val account = Account(JSONObject(record))
        val protocol = account.protocol
        stage("唤醒车辆") {
            protocol.rcAcknowledgement(post("/control/rc/remoteAwakeRequest",
                protocol.wakeRequest(account.session, account.vehicle)), account.session, account.responseSecrets)
        }
        val serial = (System.currentTimeMillis() % 100000).toString()
        var result = stage("发送控车指令") {
            protocol.controlReceipt(post("/control/rc/remoteControl",
                protocol.doorRequest(account.session, account.vehicle, account.record.getString("pin"), action, serial)),
                account.session, account.responseSecrets)
        }
        val resultSerial = result.serial ?: serial
        for (index in 0 until 5) {
            if (result.outcome in setOf(RemoteOutcome.SUCCESS, RemoteOutcome.FAILURE)) break
            Thread.sleep(1500)
            result = try {
                protocol.controlReceipt(post("/control/rc/remoteControlResult",
                    protocol.controlResultRequest(account.session, account.vehicle, resultSerial, action)),
                    account.session, account.responseSecrets)
            } catch (error: ApiFailure) {
                throw ApiFailure(error.code, "控车结果查询被拒绝，操作结果未知：${error.label}")
            } catch (_: Exception) {
                return@attempt "车辆操作结果未知，请核对车辆状态"
            }
            if (result.serial != null && result.serial != resultSerial) return@attempt "车辆操作结果编号不一致"
        }
        when (result.outcome) {
            RemoteOutcome.SUCCESS -> COMMAND_SUCCESS
            RemoteOutcome.FAILURE -> throw IOException("比亚迪服务报告操作失败")
            else -> "车辆操作结果未知，请核对车辆状态"
        }
    } }
}
