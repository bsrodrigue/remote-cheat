package dev.remotecheat

import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

class DaemonError(val code: String, message: String) : Exception("$code: $message")

/** Blocking client for PROTOCOL.md. Not thread-safe: call it from one thread only. */
class DaemonClient(host: String, port: Int, token: String) : Closeable {
    private val socket = Socket()
    private var nextId = 1

    init {
        socket.connect(InetSocketAddress(host, port), 5000)
    }

    private val reader = socket.getInputStream().bufferedReader()
    private val writer = socket.getOutputStream().bufferedWriter()

    init {
        try {
            call("hello", JSONObject().put("token", token).put("version", 1))
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun call(method: String, params: JSONObject = JSONObject()): JSONObject {
        val id = nextId++
        writer.write(JSONObject().put("id", id).put("method", method).put("params", params).toString())
        writer.write("\n")
        writer.flush()
        val line = reader.readLine() ?: throw IOException("daemon closed the connection")
        val resp = JSONObject(line)
        if (resp.optInt("id", -1) != id) throw IOException("response id mismatch")
        resp.optJSONObject("error")?.let { throw DaemonError(it.getString("code"), it.getString("message")) }
        return resp.getJSONObject("result")
    }

    override fun close() = socket.close()
}
