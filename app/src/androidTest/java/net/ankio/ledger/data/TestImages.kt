package net.ankio.ledger.data

import java.util.Base64

/** 合法的最小 PNG（2×2），用于需要经过历史内嵌图校验的测试。 */
internal object TestImages {
    val first: ByteArray = png("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGP4z8AARAwQCgAf7gP9i18U1AAAAABJRU5ErkJggg==")
    val second: ByteArray = png("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAD0lEQVR4nGNg+M8AQhAKABvyA/1tVLjHAAAAAElFTkSuQmCC")
    val third: ByteArray = png("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAD0lEQVR4nGNgYPgPRmAKABf2A/1+6zfzAAAAAElFTkSuQmCC")
    val fourth: ByteArray = png("iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAIAAAD91JpzAAAAEElEQVR4nGP4/58BiBggFAA70gf5zW9MuAAAAABJRU5ErkJggg==")

    private fun png(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)
}
