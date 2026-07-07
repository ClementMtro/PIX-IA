package com.pixia.litertserver

import java.text.SimpleDateFormat
import java.util.*

/**
 * Thread-safe circular buffer to store the last 1000 application logs.
 * Accessible via the web interface /admin/logs and the API /api/logs.
 */
object LogBuffer {
    private val buffer = ArrayDeque<String>()
    private val lock = Any()
    private const val MAX_SIZE = 1000
    private val dateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    fun add(level: String, tag: String, message: String) {
        val timestamp = dateFormat.format(Date())
        val line = "[$timestamp] $level/$tag: $message"
        synchronized(lock) {
            if (buffer.size >= MAX_SIZE) buffer.removeFirst()
            buffer.addLast(line)
        }
    }

    fun info(tag: String, message: String) = add("I", tag, message)
    fun warn(tag: String, message: String) = add("W", tag, message)
    fun error(tag: String, message: String) = add("E", tag, message)

    fun getAll(): List<String> = synchronized(lock) { buffer.toList() }

    fun getLast(n: Int): List<String> = synchronized(lock) {
        buffer.toList().takeLast(n)
    }

    fun clear() = synchronized(lock) { buffer.clear() }
}
