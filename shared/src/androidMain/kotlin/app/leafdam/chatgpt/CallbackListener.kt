package app.leafdam.chatgpt

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

private const val PATH = "/auth/callback"
private const val MAX_REQUEST = 16 * 1024
private const val READ_MILLIS = 5_000
private const val MAX_CONNECTIONS = 16

/**
 * The small HTTP listener ChatGPT sends the browser back to. It listens on 127.0.0.1 only, takes one request on
 * the exact path, and closes. Other paths get 404 and do not count, because browsers ask for icons and open spare
 * connections. Any app on the phone can reach this port, so it is a new random one each time, and the result proves
 * nothing before [SignIn] has checked its state.
 */
internal class CallbackListener private constructor(private val socket: ServerSocket, private val returnLink: String) : Closeable {
    val redirectUri = "http://127.0.0.1:${socket.localPort}$PATH"

    private val host = "127.0.0.1:${socket.localPort}"
    private val taken = AtomicBoolean()
    private val open = Semaphore(MAX_CONNECTIONS)
    private val result = CompletableDeferred<Map<String, String>>()

    init {
        thread(name = "callback-listener", isDaemon = true) {
            while (!socket.isClosed) {
                val connection = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                // One thread each: a spare connection the browser opens and never uses must not block the real one.
                if (!open.tryAcquire()) {
                    connection.close()
                    continue
                }
                thread(name = "callback-request", isDaemon = true) {
                    try {
                        serve(connection)
                    } finally {
                        open.release()
                    }
                }
            }
        }
    }

    /** The query of the one accepted callback. */
    suspend fun await(timeoutMillis: Long): Map<String, String> =
        withTimeoutOrNull(timeoutMillis) { result.await() } ?: throw Failure(Problem.SIGN_IN_TIMEOUT, "callback_timeout")

    override fun close() = socket.close()

    private fun serve(connection: Socket) {
        connection.use {
            try {
                connection.soTimeout = READ_MILLIS
                val lines = readHead(connection)?.split("\r\n") ?: return
                val (method, target) = lines.first().split(' ').takeIf { it.size == 3 } ?: return
                val sentTo = lines.firstOrNull { it.startsWith("Host:", ignoreCase = true) }?.substringAfter(':')?.trim()
                val query = when {
                    sentTo != host -> return answer(connection, "400 Bad Request", "")
                    target.substringBefore('?') != PATH -> return answer(connection, "404 Not Found", "")
                    method != "GET" -> return answer(connection, "405 Method Not Allowed", "")
                    else -> parseQuery(target.substringAfter('?', ""))
                }
                if (!taken.compareAndSet(false, true)) return answer(connection, "410 Gone", "")
                try {
                    answer(connection, "200 OK", page(returnLink))
                } finally {
                    result.complete(query)
                    close()
                }
            } catch (_: IOException) {
                // The browser went away; a callback that was already taken is still delivered above.
            }
        }
    }

    private fun readHead(connection: Socket): String? {
        val head = StringBuilder()
        val input = connection.getInputStream()
        val deadline = System.nanoTime() + READ_MILLIS * 1_000_000L
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0 || head.length >= MAX_REQUEST || System.nanoTime() > deadline) return null
            head.append(byte.toChar())
        }
        return head.toString()
    }

    private fun answer(connection: Socket, status: String, body: String) {
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        connection.getOutputStream().apply { write(head.toByteArray() + bytes); flush() }
    }

    companion object {
        /** [returnLink] opens the app again from the page; it carries no result. */
        fun open(returnLink: String): CallbackListener {
            val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
            return CallbackListener(ServerSocket().apply { bind(InetSocketAddress(loopback, 0)) }, returnLink)
        }
    }
}

/** A name that comes twice is read as empty: neither value can be trusted. */
private fun parseQuery(query: String): Map<String, String> =
    query.split('&').filter { it.isNotEmpty() }
        .groupBy({ decode(it.substringBefore('=')) }, { decode(it.substringAfter('=', "")) })
        .mapValues { (_, values) -> values.singleOrNull().orEmpty() }

private fun decode(text: String): String = try {
    URLDecoder.decode(text, "UTF-8")
} catch (_: IllegalArgumentException) {
    ""
}

/** The script takes the one-time code out of the address bar and the browser history. */
private fun page(returnLink: String) = """
<!doctype html><html lang="ko"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>잎담</title><style>body{font-family:sans-serif;margin:15vh 24px;text-align:center;line-height:1.6}
a{display:inline-block;margin-top:16px;padding:14px 24px;border-radius:12px;background:#1f5135;color:#fff;text-decoration:none}</style>
<script>history.replaceState(null,'','/auth/done')</script></head>
<body><h1>앱으로 돌아가 주세요</h1><p>로그인 확인은 앱에서 마무리해요.</p><a href="$returnLink">앱으로 돌아가기</a></body></html>
""".trim()
