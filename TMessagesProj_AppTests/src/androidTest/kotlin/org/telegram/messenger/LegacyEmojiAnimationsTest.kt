package org.telegram.messenger

import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.telegram.tgnet.TLRPC

class LegacyEmojiAnimationsTest {

    private fun stickerSet(vararg entries: Pair<String, Long>): TLRPC.TL_messages_stickerSet {
        val set = TLRPC.TL_messages_stickerSet()
        for ((emoticon, id) in entries) {
            val pack = TLRPC.TL_stickerPack()
            pack.emoticon = emoticon
            pack.documents.add(id)
            set.packs.add(pack)
            val document = TLRPC.TL_document()
            document.id = id
            set.documents.add(document)
        }
        return set
    }

    @Test
    fun resolvesDocumentsByEmoji() {
        val set = stickerSet("🍑" to 11L, "🍇" to 22L)

        assertSame(set.documents[0], LegacyEmojiAnimations.documentFor(set, "🍑"))
        assertSame(set.documents[1], LegacyEmojiAnimations.documentFor(set, "🍇"))

        assertNull(LegacyEmojiAnimations.documentFor(set, "🎉"))
        assertNull(LegacyEmojiAnimations.documentFor(TLRPC.TL_messages_stickerSet(), "🍑"))
        assertNull(LegacyEmojiAnimations.documentFor(null, "🍑"))
        assertNull(LegacyEmojiAnimations.documentFor(set, null))
    }
}
