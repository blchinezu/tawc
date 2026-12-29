package me.phie.tawc.terminal

/** [SshPasswords.Seal] without Android's keystore: turns the bytes around. [broken]: a device whose key is gone. */
class TestSeal : SshPasswords.Seal {
    var broken = false

    override fun close(plain: ByteArray): ByteArray = plain.reversedArray()
    override fun open(sealed: ByteArray): ByteArray? = if (broken) null else sealed.reversedArray()
}
