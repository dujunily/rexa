package dev.namnv.rexc.presentation.chat

import kotlinx.collections.immutable.toPersistentList
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCacheTest {
  private fun model(
    items: List<ChatItem>,
    phase: ChatPhase = ChatPhase.WORKING,
    cwd: String = "/tmp/project",
    model: String = "Opus 5",
    effort: String = "max",
  ) = ChatUiModel(
    cwd = cwd,
    items = items.toPersistentList(),
    phase = phase,
    model = model,
    effort = effort,
  )

  private fun text(id: String, atMs: Long, images: List<ChatImage> = emptyList()) =
    ChatItem(id = id, kind = ChatKind.ASSISTANT, text = "message $id", images = images, atMs = atMs)

  @Test
  fun a_cached_timeline_comes_back_as_it_went_in() {
    val items = listOf(text("a:0", 10), text("b:0", 20), text("c:0", 30))
    val restored = ChatCacheCodec.decode(ChatCacheCodec.encode(model(items)))
    assertEquals(items, restored?.items)
    assertEquals(ChatPhase.WORKING, restored?.phase)
    assertEquals("/tmp/project", restored?.cwd)
    assertEquals("Opus 5", restored?.model)
    assertEquals("max", restored?.effort)
  }

  @Test
  fun the_loading_note_is_never_cached() {
    val items = listOf(
      ChatItem(id = "rexc-replay-loading:0", kind = "note", text = "Loading 3 messages…", atMs = 1),
      text("a:0", 10),
    )
    val restored = ChatCacheCodec.decode(ChatCacheCodec.encode(model(items)))
    assertEquals(listOf("a:0"), restored?.items?.map { it.id })
  }

  @Test
  fun only_the_newest_messages_are_kept() {
    val many = (0 until ChatCacheCodec.MAX_ITEMS + 50).map { text("m$it:0", it.toLong()) }
    val restored = ChatCacheCodec.decode(ChatCacheCodec.encode(model(many)))
    assertEquals(ChatCacheCodec.MAX_ITEMS, restored?.items?.size)
    // The newest half survives; the oldest fall off.
    assertEquals("m50:0", restored?.items?.first()?.id)
    assertEquals("m${ChatCacheCodec.MAX_ITEMS + 49}:0", restored?.items?.last()?.id)
  }

  @Test
  fun pictures_beyond_the_budget_keep_their_place_without_their_bytes() {
    val big = "x".repeat(ChatCacheCodec.MAX_PICTURE_BYTES / 2 + 1)
    val items = listOf(
      text("old:0", 10, images = listOf(ChatImage("image/png", big))),
      text("new:0", 20, images = listOf(ChatImage("image/png", big))),
    )
    val restored = ChatCacheCodec.decode(ChatCacheCodec.encode(model(items)))
    assertEquals("an old picture loses its bytes, not its message", 2, restored?.items?.size ?: 0)
    assertEquals("", restored?.items?.first()?.images?.single()?.data)
    assertEquals(big, restored?.items?.last()?.images?.single()?.data)
  }

  @Test
  fun a_file_of_another_version_is_ignored() {
    val stale = Json { encodeDefaults = true }.encodeToString(CachedChat.serializer(), CachedChat(version = 99))
    assertNull(ChatCacheCodec.decode(stale))
    assertNull(ChatCacheCodec.decode("not json"))
  }

  @Test
  fun an_empty_timeline_round_trips() {
    val restored = ChatCacheCodec.decode(ChatCacheCodec.encode(model(emptyList())))
    assertTrue(restored?.items?.isEmpty() == true)
    assertEquals(ChatPhase.WORKING, restored?.phase)
  }
}
