package dev.mutakt.jvm

import java.io.File
import java.nio.charset.Charset

private enum class State { BETWEEN, WORD, QUOTED, ESCAPE, CONTINUATION, COMMENT }

/** The launcher tokenizes native bytes before decoding each argument. Windows opens the file in text mode. */
internal fun javaArgumentFileTokens(bytes: ByteArray, charset: Charset): List<String> {
    val raw = bytes.toString(Charsets.ISO_8859_1)
    val input = if (File.separatorChar == '\\') raw.substringBefore('\u001a').replace("\r\n", "\n") else raw
    val result = mutableListOf<String>()
    val token = StringBuilder()
    var state = State.BETWEEN
    var quote = '"'
    // Quotes, escapes and completed 4096-byte reads commit fragments. A comment drops only the pending fragment.
    var committed = 0
    fun finish() {
        result += token.toString().toByteArray(Charsets.ISO_8859_1).toString(charset)
        token.clear()
        committed = 0
        state = State.BETWEEN
    }
    for ((offset, ch) in input.withIndex()) {
        if (offset % 4096 == 0 && (state == State.WORD || state == State.QUOTED)) committed = token.length
        val newline = ch == '\r' || ch == '\n'
        val whitespace = newline || ch == ' ' || ch == '\t' || ch == '\u000c'
        when (state) {
            State.COMMENT -> {
                if (newline) state = State.BETWEEN
                continue
            }
            State.ESCAPE -> {
                if (newline) state = State.CONTINUATION else {
                    val escaped = when (ch) {
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'f' -> '\u000c'
                        else -> ch
                    }
                    token.append(escaped)
                    committed = token.length
                    state = State.QUOTED
                }
                continue
            }
            State.BETWEEN, State.CONTINUATION -> {
                if (whitespace) continue
                state = if (state == State.BETWEEN) State.WORD else State.QUOTED
            }
            else -> Unit
        }
        when {
            newline || (state == State.WORD && whitespace) -> finish()
            state == State.WORD && ch == '#' -> {
                token.setLength(committed)
                state = State.COMMENT
            }
            state == State.QUOTED && ch == '\\' -> {
                committed = token.length
                state = State.ESCAPE
            }
            (ch == '"' || ch == '\'') && (state == State.WORD || ch == quote) -> {
                committed = token.length
                quote = ch
                state = if (state == State.WORD) State.QUOTED else State.WORD
            }
            else -> token.append(ch)
        }
    }
    if ((state == State.WORD || state == State.QUOTED) && token.isNotEmpty()) finish()
    return result
}
