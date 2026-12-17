package dev.suanniao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DoubaoAsrTest {
    private fun encodeReply(type: String, code: Long, message: String, json: String): ByteArray {
        val out = ByteArrayOutputStream()
        fun varint(v0: Long) {
            var v = v0
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
        fun str(field: Int, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            varint(((field shl 3) or 2).toLong())
            varint(b.size.toLong())
            out.write(b)
        }
        str(4, type)
        varint((5 shl 3).toLong())
        varint(code)
        str(6, message)
        str(7, json)
        return out.toByteArray()
    }

    @Test
    fun protobufRequestAndParseRoundTrip() {
        val req = DoubaoAsr.request(
            method = "StartSession",
            rid = "rid-1",
            token = "tok-1",
            payload = """{"ok":true}""",
            audio = byteArrayOf(1, 2, 3),
            seq = 7,
        ).toByteArray()
        assertTrue(req.isNotEmpty())
        val asText = String(req, Charsets.UTF_8)
        assertTrue(asText.contains("ASR"))
        assertTrue(asText.contains("StartSession"))
        assertTrue(asText.contains("rid-1"))

        val replyBytes = encodeReply("TaskFinished", 200L, "OK", """{"text":"你好"}""")
        val reply = DoubaoAsr.parse(replyBytes)
        assertEquals("TaskFinished", reply.type)
        assertEquals(200L, reply.code)
        assertEquals("OK", reply.message)
        assertEquals("""{"text":"你好"}""", reply.json)
    }

    @Test
    fun parseRejectsMalformedAndTruncatedProtobuf() {
        // 截断的 varint（最高位为 1 没有结束字节）
        assertThrows(IllegalStateException::class.java) {
            DoubaoAsr.parse(byteArrayOf(0x80.toByte()))
        }
        // 长度声明越界（field 4 len=100，实际没有后续字节）
        assertThrows(IllegalStateException::class.java) {
            DoubaoAsr.parse(byteArrayOf(((4 shl 3) or 2).toByte(), 100))
        }
        // 不认识的 wire type 3 (start group)
        assertThrows(IllegalStateException::class.java) {
            DoubaoAsr.parse(byteArrayOf(((4 shl 3) or 3).toByte()))
        }
    }

    @Test
    fun joinAndLocalNormalization() {
        assertEquals("hello world", DoubaoAsr.join("hello", "world"))
        assertEquals("你好，世界", DoubaoAsr.join("你好", "世界"))
        assertEquals("你好。世界", DoubaoAsr.join("你好。", "世界"))
        assertEquals("你好，世界！", LocalAsr.normalize("你好 ， 世界 ！"))
        assertEquals("hello world", LocalAsr.normalize("。hello world"))
        assertEquals("你好。", LocalAsr.withEnding("你好"))
        assertEquals("hello.", LocalAsr.withEnding("hello"))
        assertEquals("已经结束。", LocalAsr.withEnding("已经结束。"))
    }

    @Test
    fun midSpeechFallbackPreservesSubstantialCloudPrefix() {
        assertTrue(!DoubaoAsr.shouldPreserveCloudPrefix("", fallbackOverflow = false))
        assertTrue(!DoubaoAsr.shouldPreserveCloudPrefix("你好呀", fallbackOverflow = false))
        assertTrue(DoubaoAsr.shouldPreserveCloudPrefix("你好世界今天天气真好", fallbackOverflow = false))
        assertTrue(DoubaoAsr.shouldPreserveCloudPrefix("短句", fallbackOverflow = true))
        assertTrue(!DoubaoAsr.shouldPreserveCloudPrefix("", fallbackOverflow = true))

        assertEquals("今天天气很好，明天也一样", DoubaoAsr.joinLocalFallback("今天天气很好", "明天也一样", finished = false))
        assertEquals("今天天气很好。", DoubaoAsr.joinLocalFallback("今天天气很好", "", finished = true))
        assertEquals("今天天气很好", DoubaoAsr.joinLocalFallback("今天天气很好", "", finished = false))
        assertEquals("本地结果", DoubaoAsr.joinLocalFallback("", "本地结果", finished = false))
    }
}
