package app.leafdam.fake

import java.io.File
import java.security.MessageDigest

/**
 * The fake server as a program: `./gradlew :fakeOpenAi:run --args="8765 <folder>"`. An emulator reaches it at
 * `http://10.0.2.2:8765`. Each request is one line on the screen without any secret; photos and the text of each
 * question go to the folder, when one is given. `curl 'http://127.0.0.1:8765/fake/mode?set=DECLINE'` changes [Mode].
 */
fun main(args: Array<String>) {
    val port = args.getOrNull(0)?.toInt() ?: 8765
    val folder = args.getOrNull(1)?.let(::File)?.apply { mkdirs() }
    val server = FakeOpenAi(port = port, askInBrowser = true)
    var questions = 0
    server.onRequest = { request ->
        val more = if (request.path == FakeOpenAi.RESPONSES) {
            questions++
            val body = request.json
            request.images.forEachIndexed { index, jpeg -> folder?.resolve("question-$questions-photo-${index + 1}.jpg")?.writeBytes(jpeg) }
            folder?.resolve("question-$questions.txt")?.writeText(request.texts.joinToString("\n"))
            " store=${body["store"]} stream=${body["stream"]} fields=${body.keys} photos=" +
                request.images.map { jpeg -> "${jpeg.size}B sha256:${sha(jpeg)} metadata:${segments(jpeg)}" } + " text=${request.texts}"
        } else {
            ""
        }
        println("${request.method} ${request.path} user-agent=${request.headers["user-agent"]}$more")
    }
    println("fake OpenAI on ${server.url}, mode ${server.mode}")
    Thread.currentThread().join()
}

private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }

/** Names of the JPEG's segments that can hold something else than the picture. */
fun segments(jpeg: ByteArray): List<String> = buildList {
    fun byte(at: Int) = jpeg[at].toInt() and 0xFF
    var at = 2
    while (at + 4 <= jpeg.size && byte(at) == 0xFF) {
        val marker = byte(at + 1)
        if (marker == 0xDA) break
        if (marker in 0xE1..0xEF) add("APP${marker - 0xE0}")
        if (marker == 0xFE) add("COMMENT")
        at += 2 + (byte(at + 2) shl 8) + byte(at + 3)
    }
}
