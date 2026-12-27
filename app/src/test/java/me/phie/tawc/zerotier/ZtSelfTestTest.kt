package me.phie.tawc.zerotier

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZtSelfTestTest {
    @Test
    fun `each error once, with its protocol`() {
        val out = """
            bash: connect: Network is unreachable
            bash: line 1: /dev/udp/192.0.2.1/9: Network is unreachable
            bash: connect: Operation not permitted
            bash: line 1: /dev/tcp/192.0.2.1/9: Operation not permitted
            bash: connect: Network is unreachable
            bash: line 1: /dev/udp/192.0.2.1/9: Network is unreachable
        """.trimIndent()
        assertEquals("udp: Network is unreachable, tcp: Operation not permitted", ZtSelfTest.errors(out))
    }

    @Test
    fun `nothing about the connections`() {
        assertNull(ZtSelfTest.errors(""))
        assertNull(ZtSelfTest.errors("mesg: ttyname failed: No such device\n"))
    }
}
