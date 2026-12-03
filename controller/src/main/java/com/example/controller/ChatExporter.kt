package com.example.controller

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.zip.ZipInputStream

// Turns the official claude.ai export (zip or conversations.json) into one txt file.
// It reads and writes as a stream, so a very large export does not use much memory.
object ChatExporter {

    class Result(val chats: Int, val messages: Int)

    private class State {
        var chats = 0
        var msgs = 0
        var last = 0L
    }

    private class Msg(val fromClaude: Boolean, val text: String)

    fun export(ctx: Context, input: Uri, output: Uri, onlyReplies: Boolean, progress: (String) -> Unit): Result {
        val st = State()
        val rawIn = ctx.contentResolver.openInputStream(input) ?: throw Exception("cannot open the export file")
        val os = try {
            ctx.contentResolver.openOutputStream(output, "wt")
        } catch (e: Exception) {
            null
        }
        if (os == null) {
            rawIn.close()
            throw Exception("cannot write the txt file")
        }
        try {
            val buf = BufferedInputStream(rawIn, 65536)
            buf.mark(4)
            val b0 = buf.read()
            val b1 = buf.read()
            buf.reset()
            val src: InputStream
            if (b0 == 0x50 && b1 == 0x4B) {
                val z = ZipInputStream(buf)
                var found = false
                while (true) {
                    val e = z.nextEntry ?: break
                    val n = e.name.lowercase()
                    if (!e.isDirectory && (n == "conversations.json" || n.endsWith("/conversations.json"))) {
                        found = true
                        break
                    }
                }
                if (!found) throw Exception("conversations.json was not found inside the zip")
                src = z
            } else {
                src = buf
            }
            val w = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8), 65536)
            val r = JsonReader(InputStreamReader(src, Charsets.UTF_8))
            if (r.peek() != JsonToken.BEGIN_ARRAY) {
                throw Exception("this is not a claude.ai chat export (expected conversations.json)")
            }
            r.beginArray()
            while (r.hasNext()) {
                readConversation(r, w, onlyReplies, st)
                val now = System.currentTimeMillis()
                if (now - st.last > 400) {
                    st.last = now
                    progress("Exporting... " + st.chats + " chats, " + st.msgs + " messages")
                }
            }
            r.endArray()
            w.flush()
        } finally {
            try {
                os.close()
            } catch (e: Exception) {
            }
            try {
                rawIn.close()
            } catch (e: Exception) {
            }
        }
        return Result(st.chats, st.msgs)
    }

    private fun readConversation(r: JsonReader, w: BufferedWriter, onlyReplies: Boolean, st: State) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return
        }
        var name = ""
        var created = ""
        var wroteHeader = false
        r.beginObject()
        while (r.hasNext()) {
            val key = r.nextName()
            if (key == "name" && r.peek() == JsonToken.STRING) {
                name = r.nextString()
            } else if (key == "created_at" && r.peek() == JsonToken.STRING) {
                created = r.nextString()
            } else if (key == "chat_messages" && r.peek() == JsonToken.BEGIN_ARRAY) {
                r.beginArray()
                while (r.hasNext()) {
                    val m = readMessage(r)
                    if (m == null) continue
                    if (onlyReplies && !m.fromClaude) continue
                    if (m.text.isBlank()) continue
                    if (!wroteHeader) {
                        wroteHeader = true
                        st.chats++
                        w.write("==============================\n")
                        w.write("CHAT: " + (if (name.isBlank()) "(untitled)" else name) + "\n")
                        if (created.isNotBlank()) w.write("DATE: " + created + "\n")
                        w.write("==============================\n\n")
                    }
                    w.write(if (m.fromClaude) "[Claude]\n" else "[You]\n")
                    w.write(m.text.trim())
                    w.write("\n\n")
                    st.msgs++
                }
                r.endArray()
            } else {
                r.skipValue()
            }
        }
        r.endObject()
        if (wroteHeader) w.write("\n")
    }

    private fun readMessage(r: JsonReader): Msg? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return null
        }
        var sender = ""
        var plain = ""
        val sb = StringBuilder()
        r.beginObject()
        while (r.hasNext()) {
            val key = r.nextName()
            if ((key == "sender" || key == "role") && r.peek() == JsonToken.STRING) {
                sender = r.nextString()
            } else if (key == "text" && r.peek() == JsonToken.STRING) {
                plain = r.nextString()
            } else if (key == "content" && r.peek() == JsonToken.BEGIN_ARRAY) {
                readBlocks(r, sb)
            } else {
                r.skipValue()
            }
        }
        r.endObject()
        val body = if (sb.isNotEmpty()) sb.toString() else plain
        return Msg(sender == "assistant", body)
    }

    private fun readBlocks(r: JsonReader, sb: StringBuilder) {
        r.beginArray()
        while (r.hasNext()) {
            if (r.peek() != JsonToken.BEGIN_OBJECT) {
                r.skipValue()
                continue
            }
            var type = ""
            var text = ""
            r.beginObject()
            while (r.hasNext()) {
                val k = r.nextName()
                if (k == "type" && r.peek() == JsonToken.STRING) {
                    type = r.nextString()
                } else if (k == "text" && r.peek() == JsonToken.STRING) {
                    text = r.nextString()
                } else {
                    r.skipValue()
                }
            }
            r.endObject()
            if ((type == "text" || type == "voice_note" || type == "") && text.isNotEmpty()) {
                if (sb.isNotEmpty()) sb.append("\n\n")
                sb.append(text)
            }
        }
        r.endArray()
    }
}
