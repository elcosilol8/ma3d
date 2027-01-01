package dev.ma3d.cli

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** The byte stream is not a well-formed LSP base-protocol stream. */
public class LspTransportException(
    message: String,
) : Exception(message)

/**
 * LSP base protocol framing over stdio: ASCII headers terminated by
 * `\r\n\r\n` (bare `\n\n` accepted), a mandatory `Content-Length` in
 * bytes, then exactly that many UTF-8 bytes of JSON. This is the
 * transport editors (VS Code, JetBrains, Neovim, Helix) speak to
 * `ma3d lsp`; stdout carries protocol only, diagnostics go to stderr
 * or a log file.
 *
 * Robustness rules: header names are case-insensitive, unknown headers
 * are ignored, a `Content-Type` charset other than UTF-8 is rejected,
 * messages are capped at [MAX_MESSAGE_BYTES] so a broken client cannot
 * make the server buffer unbounded input, and invalid UTF-8 fails
 * loudly instead of silently corrupting positions.
 */
public object LspTransport {
    public const val MAX_MESSAGE_BYTES: Int = 16 * 1024 * 1024
    private const val MAX_HEADER_BYTES: Int = 8 * 1024

    /**
     * Reads one message, or null on clean EOF before any header byte.
     * Throws [LspTransportException] on malformed framing or EOF in
     * the middle of a message.
     */
    public fun readMessage(input: InputStream): String? {
        val header = readHeader(input) ?: return null
        val length = contentLength(header)
        val body = readExactly(input, length)
        return decodeUtf8(body)
    }

    /** Writes one framed message and flushes, so editors see it now. */
    public fun writeMessage(
        output: OutputStream,
        message: String,
    ) {
        val body = message.toByteArray(StandardCharsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        output.write(header)
        output.write(body)
        output.flush()
    }

    private fun readHeader(input: InputStream): String? {
        val bytes = mutableListOf<Byte>()
        var matched = 0
        while (true) {
            val next = input.read()
            if (next < 0) {
                if (bytes.isEmpty()) return null
                throw LspTransportException("EOF inside LSP headers (${bytes.size} bytes read)")
            }
            bytes += next.toByte()
            if (bytes.size > MAX_HEADER_BYTES) {
                throw LspTransportException("LSP headers exceed $MAX_HEADER_BYTES bytes")
            }
            // Accept \r\n\r\n and, leniently, \n\n as the terminator.
            matched =
                when {
                    next == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                    next == '\n'.code && matched == 1 -> 2
                    next == '\n'.code && matched == 3 -> 4
                    next == '\n'.code && matched == 0 -> -1
                    next == '\n'.code && matched == -1 -> 4
                    else -> 0
                }
            if (matched == 4) {
                return String(bytes.toByteArray(), StandardCharsets.US_ASCII)
            }
        }
    }

    private fun contentLength(header: String): Int {
        var length: Int? = null
        for (line in header.split("\r\n", "\n")) {
            if (line.isBlank()) continue
            val separator = line.indexOf(':')
            if (separator <= 0) throw LspTransportException("malformed LSP header line: $line")
            val name = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            when (name) {
                "content-length" ->
                    length =
                        value.toIntOrNull()
                            ?: throw LspTransportException("invalid Content-Length: $value")
                "content-type" -> {
                    val charset =
                        value
                            .split(';')
                            .map { it.trim() }
                            .firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                            ?.substringAfter('=')
                            ?.trim()
                            ?.trim('"')
                    if (charset != null && !charset.equals("utf-8", ignoreCase = true)) {
                        throw LspTransportException("unsupported LSP charset: $charset (utf-8 only)")
                    }
                }
                else -> Unit // Unknown headers are ignored per spec.
            }
        }
        val resolved = length ?: throw LspTransportException("missing Content-Length header")
        if (resolved < 0 || resolved > MAX_MESSAGE_BYTES) {
            throw LspTransportException("Content-Length $resolved outside 0..$MAX_MESSAGE_BYTES")
        }
        return resolved
    }

    private fun readExactly(
        input: InputStream,
        length: Int,
    ): ByteArray {
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val chunk = input.read(body, read, length - read)
            if (chunk < 0) {
                throw LspTransportException("EOF inside LSP message body ($read of $length bytes)")
            }
            read += chunk
        }
        return body
    }

    private fun decodeUtf8(body: ByteArray): String {
        val decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(body)).toString()
        } catch (error: java.nio.charset.CharacterCodingException) {
            throw LspTransportException("LSP message is not valid UTF-8: ${error.message}")
        }
    }
}

/**
 * Runs an [LspSession] over byte streams until `exit` or EOF: the
 * `ma3d lsp --stdio` loop. Returns the process exit code (0 only when
 * the client shut the server down properly). Transport failures are
 * logged and return 1; they are never written to the protocol stream.
 */
public object LspStdio {
    public fun run(
        input: InputStream,
        output: OutputStream,
        log: (String) -> Unit = { System.err.println("rotlang-lsp: $it") },
    ): Int {
        val session = LspSession(log = log)
        log("listening on stdio (${Toolchain.NAME} ${Toolchain.VERSION})")
        try {
            while (!session.exitRequested) {
                val message = LspTransport.readMessage(input) ?: break
                for (response in session.handle(message)) {
                    LspTransport.writeMessage(output, response)
                }
            }
        } catch (error: LspTransportException) {
            log("transport error: ${error.message}")
            return 1
        }
        log("session ended (exit code ${session.exitCode})")
        return session.exitCode
    }

    /** Log sink appending timestamp-free lines to [file] (local only). */
    public fun fileLog(file: File): (String) -> Unit {
        file.parentFile?.mkdirs()
        return { line -> file.appendText("rotlang-lsp: $line\n") }
    }
}
