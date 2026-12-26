package com.github.tvbox.osc.mobile.ui.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PicNormalizeTest {

    @Test
    fun `协议相对与单斜杠补全`() {
        assertEquals("https://cdn.example.com/a.jpg", normalizePicUrl("//cdn.example.com/a.jpg", 9978))
        assertEquals("https://cdn.example.com/a.jpg", normalizePicUrl("https:/cdn.example.com/a.jpg", 9978))
        assertEquals("https://cdn.example.com/a.jpg", normalizePicUrl("https:\\/\\/cdn.example.com\\/a.jpg", 9978))
    }

    @Test
    fun `proxy与写死9978换实际端口`() {
        assertEquals(
            "http://127.0.0.1:9980/proxy?do=py&type=img&url=x",
            normalizePicUrl("proxy://do=py&type=img&url=x", 9980),
        )
        assertEquals(
            "http://127.0.0.1:9980/proxy?do=py&type=img",
            normalizePicUrl("http://127.0.0.1:9978/proxy?do=py&type=img", 9980),
        )
    }

    @Test
    fun `本地与相对路径转file`() {
        assertTrue(normalizePicUrl("/storage/emulated/0/pic/a b.jpg", 9978).startsWith("file:///storage/emulated/0/pic/a%20b.jpg"))
        assertTrue(normalizePicUrl("covers/a.jpg", 9978).startsWith("file:///storage/emulated/0/covers/a.jpg"))
        assertTrue(normalizePicUrl("clan://localhost/本地/a.jpg", 9978).startsWith("file:///storage/emulated/0/"))
    }

    @Test
    fun `中文空格编码与裸base64`() {
        assertEquals(
            "https://cdn.example.com/%E6%B5%B7%20%E6%8A%A5.jpg",
            normalizePicUrl("https://cdn.example.com/海 报.jpg", 9978),
        )
        val b64 = "/9j/" + "A".repeat(200)
        assertEquals("data:image/jpeg;base64,$b64", normalizePicUrl(b64, 9978))
    }
}
