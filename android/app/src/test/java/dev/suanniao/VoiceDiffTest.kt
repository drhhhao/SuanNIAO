package dev.suanniao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceDiffTest {
    @Test
    fun commonPrefixNeverSplitsSurrogatePairs() {
        assertEquals(2, VoiceButton.commonCodePointPrefixLength("abc", "abx"))
        assertEquals(2, VoiceButton.commonCodePointPrefixLength("你好呀", "你好吗"))
        // 😀 = U+1F600 (\uD83D\uDE00), 😎 = U+1F60E (\uD83D\uDE0E)：共享高代理 \uD83D，但绝不能在中间切断
        assertEquals(2, VoiceButton.commonCodePointPrefixLength("hi😀", "hi😎"))
        // 👍 = U+1F44D (\uD83D\uDC4D)：完整相同 emoji 时长度计为 2 个 char（总长 4）
        assertEquals(4, VoiceButton.commonCodePointPrefixLength("hi👍a", "hi👍b"))
    }

    @Test
    fun liveBackspaceCapSupportsLongDoubaoRevisions() {
        assertEquals(200, VoiceButton.MAX_SAFE_LIVE_BACKSPACES)

        // 真实案例 1：豆包二遍改前面数字（2.0.3 -> 2.6.3，回退 25 字）
        val sent1 = "2.0.3，2.0.4 这两个可以保留，但内容需要缩减"
        val text1 = "2.6.3、2.6.4，这两个可以保留，但内容需要缩减，感觉可以以表格为主。"
        val e1 = VoiceButton.computeLiveEdit(sent1, text1, lockedLen = 0)
        assertFalse(e1.clamped)
        assertEquals(25, e1.delete)
        assertEquals("6.3、2.6.4，这两个可以保留，但内容需要缩减，感觉可以以表格为主。", e1.insert)
        assertEquals(text1, e1.nextSent)

        // 真实案例 2：豆包三遍删掉开头“然后”（回退 30 字）
        val sent2 = "然后散热部分的话，需要自己单独做。就是 CPU 啊？然后计算"
        val text2 = "散热部分的话需要自己单独做，就是 CPU 啊，然后计算卡这部分的散热。"
        val e2 = VoiceButton.computeLiveEdit(sent2, text2, lockedLen = 0)
        assertFalse(e2.clamped)
        assertEquals(sent2.length, e2.delete)
        assertEquals(text2, e2.insert)

        // 真实案例 3：75 字长句，豆包三遍改第 11 字标点（回退 65 字）
        val sent3 = "这个地月大规模的建设。需要这个智能的 AI，但它又不是普通的那种小模型，肯定是可以用作于决策的嘛。比方说现在的很高级的 GPT，像 Cloud 这种。"
        val text3 = "这个地月大规模的建设，需要这个智能的 AI，但它又不是普通的那种小模型，肯定是可以用作于决策的嘛。比方说现在的很高级的 GPT，像 Cloud 这种。"
        val e3 = VoiceButton.computeLiveEdit(sent3, text3, lockedLen = 0)
        assertFalse(e3.clamped)
        assertEquals(sent3.length - 10, e3.delete)
        assertTrue(e3.insert.startsWith("，需要这个智能的 AI"))
    }

    @Test
    fun lockedPrefixNeverBackspacesPastCursorAndKeepsStreaming() {
        // 锁定模式下用户在“第一句。”后按了回车（lockedLen = 4），接着说“第二”
        // 豆包把锁定前的“。”改成“，”，并在末尾追加“句”
        val e1 = VoiceButton.computeLiveEdit("第一句。第二", "第一句，第二句", lockedLen = 4)
        assertFalse(e1.clamped)
        assertEquals(0, e1.delete)
        assertEquals("句", e1.insert)
        assertEquals(4, e1.nextLockedLen)

        // 豆包删掉锁定前的“然后”且改了标点（偏移 -2），末尾新增“第二”
        val e2 = VoiceButton.computeLiveEdit("然后第一句。", "第一句，第二", lockedLen = 6)
        assertFalse(e2.clamped)
        assertEquals(0, e2.delete)
        assertEquals("第二", e2.insert)
        assertEquals(4, e2.nextLockedLen)
    }

    @Test
    fun extremeRevisionFreezesPrefixInsteadOfGoingOffline() {
        val body = "测试内容".repeat(60) // 240 字
        val sent = "甲$body"
        val text = "乙${body}新尾巴"
        val edit = VoiceButton.computeLiveEdit(sent, text, lockedLen = 0, maxBackspaces = 200)
        assertTrue(edit.clamped)
        assertEquals(0, edit.delete)
        assertEquals("新尾巴", edit.insert)
        assertEquals(text, edit.nextSent)
    }
}
