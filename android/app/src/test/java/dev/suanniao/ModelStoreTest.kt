package dev.suanniao

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL

class ModelStoreTest {
    @Test
    fun rangeStartParsesContentRange() {
        assertEquals(1234L, ModelStore.rangeStart("bytes 1234-5678/9999"))
        assertEquals(0L, ModelStore.rangeStart("bytes 0-99/100"))
        assertEquals(-1L, ModelStore.rangeStart(null))
        assertEquals(-1L, ModelStore.rangeStart("invalid"))
    }

    @Test
    fun allowedUrlEnforcesAllowlist() {
        assertTrue(ModelStore.allowedUrl(URL("https://github.com/drhhhao/SuanNIAO/releases/download/v1/model.tar"), false))
        assertTrue(ModelStore.allowedUrl(URL("https://objects.githubusercontent.com/a/b"), false))
        assertTrue(ModelStore.allowedUrl(URL("https://gitee.com/drhhhao_0/SuanNIAO"), false))
        assertFalse(ModelStore.allowedUrl(URL("http://github.com/a/b"), false))
        assertFalse(ModelStore.allowedUrl(URL("https://evilgithub.com/a/b"), false))
        assertFalse(ModelStore.allowedUrl(URL("https://evil.com/a/b"), false))
        assertTrue(ModelStore.allowedUrl(URL("http://127.0.0.1:8080/a.tar"), true))
    }

    @Test
    fun safeNameRejectsTraversalAndDotfiles() {
        assertTrue(ModelStore.SAFE_NAME.matches("encoder.int8.onnx"))
        assertFalse(ModelStore.SAFE_NAME.matches(".hidden"))
        assertFalse(ModelStore.SAFE_NAME.matches("../evil.onnx"))
        assertFalse(ModelStore.SAFE_NAME.matches("a/b.onnx"))
    }
}
