package dev.namnv.rexc.presentation.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlinx.collections.immutable.persistentListOf

class ChatControllerTest {
  private fun item(id: String, text: String = id, kind: String = ChatKind.ASSISTANT) =
    ChatItem(id = id, kind = kind, text = text)

  @Test
  fun merged_appendsNewIdsInArrivalOrder() {
    val before = persistentListOf(item("a"))
    val after = before.merged(listOf(item("b"), item("c")), emptyList())
    assertEquals(listOf("a", "b", "c"), after.map { it.id })
  }

  @Test
  fun merged_replacesByIdWhereTheItemStands() {
    val before = persistentListOf(item("a", "one"), item("b"), item("c", "three"))
    val after = before.merged(listOf(item("a", "one, more"), item("c", "three, more")), emptyList())
    assertEquals(listOf("a", "b", "c"), after.map { it.id })
    assertEquals("one, more", after[0].text)
    assertEquals("three, more", after[2].text)
  }

  @Test
  fun merged_aResentSnapshotDoesNotDuplicate() {
    // The engine re-sends the whole timeline after a reconnect; ids are stable across it.
    val before = persistentListOf(item("a"), item("b"))
    val after = before.merged(listOf(item("a"), item("b")), emptyList())
    assertEquals(listOf("a", "b"), after.map { it.id })
  }

  @Test
  fun merged_removesWhatTheEngineTrimmed() {
    val before = persistentListOf(item("a"), item("b"), item("c"))
    val after = before.merged(emptyList(), listOf("a", "c"))
    assertEquals(listOf("b"), after.map { it.id })
  }

  @Test
  fun merged_anItemBothUpsertedAndRemovedIsGone() {
    val before = persistentListOf(item("a"))
    val after = before.merged(listOf(item("a", "late")), listOf("a"))
    assertEquals(emptyList<String>(), after.map { it.id })
  }

  @Test
  fun merged_withNothingToDoKeepsTheSameList() {
    val before = persistentListOf(item("a"))
    assertSame(before, before.merged(emptyList(), emptyList()))
  }

  @Test
  fun mergedChronologically_placesAPageOfEarlierMessagesAboveWhatTheListHas() {
    // A page of earlier messages arrives after the newest ones; the transcript's timestamps
    // put it back where it belongs, above them.
    fun at(id: String, ms: Long) = ChatItem(id = id, kind = ChatKind.ASSISTANT, text = id, atMs = ms)
    val before = persistentListOf(at("c", 300), at("d", 400))
    val after = before.mergedChronologically(listOf(at("a", 100), at("b", 200)), emptyList())
    assertEquals(listOf("a", "b", "c", "d"), after.map { it.id })
  }

  @Test
  fun mergedChronologically_keepsOneRecordsItemsInTheOrderTheyCame() {
    // Thinking and its tool call share one record's timestamp; arrival order must survive.
    fun at(id: String, ms: Long) = ChatItem(id = id, kind = ChatKind.ASSISTANT, text = id, atMs = ms)
    val after = persistentListOf<ChatItem>().mergedChronologically(
      listOf(at("thought", 50), at("call", 50), at("text", 60)),
      emptyList(),
    )
    assertEquals(listOf("thought", "call", "text"), after.map { it.id })
  }
}
