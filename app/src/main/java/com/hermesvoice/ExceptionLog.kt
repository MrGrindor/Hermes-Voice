package com.hermesvoice

private val HTTP_STATUS = Regex("HTTP (\\d{3})\\b")

/**
 * A failure for the log: its type and, if the message has one, the HTTP status. Never the message
 * itself, which can hold the server's address or whatever the server answered.
 */
internal fun describeForLog(e: Throwable): String {
    val status = e.message?.let { HTTP_STATUS.find(it) }?.value
    return if (status == null) e.javaClass.simpleName else "${e.javaClass.simpleName}: $status"
}
