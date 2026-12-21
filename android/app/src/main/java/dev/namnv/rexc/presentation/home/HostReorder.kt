package dev.namnv.rexc.presentation.home

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** [order] with [id] moved to index [to]; unchanged when it is unknown. */
fun moveId(order: List<String>, id: String, to: Int): List<String> {
  val from = order.indexOf(id)
  if (from < 0 || from == to) return order
  return order.toMutableList().apply { add(to.coerceIn(0, size - 1), removeAt(from)) }
}

/** The id [id] now sits in front of in [order], null when it is last: what the engine's move call needs. */
fun beforeIdOf(order: List<String>, id: String): String? = order.getOrNull(order.indexOf(id) + 1)

/** [hosts] arranged by [order]; hosts missing from it keep their place at the end. */
fun arrange(hosts: List<HostUi>, order: List<String>?): List<HostUi> {
  if (order == null) return hosts
  val byId = hosts.associateBy { it.id }
  return order.mapNotNull(byId::get) + hosts.filter { it.id !in order }
}

/**
 * Long-press drag of one host card inside the home list. A card is several list items (its
 * header, then a row per session, tab and pane), so a host is found by the keys the rows carry,
 * and every one of its rows follows the same translation. [order] is the arrangement shown while
 * dragging and until the engine confirms it.
 */
@Stable
class HostReorderState(private val list: LazyListState, private val onDrop: (id: String, before: String?) -> Unit) {
  var order by mutableStateOf<List<String>?>(null)
    private set
  var dragging by mutableStateOf<String?>(null)
    private set
  private var travelled by mutableFloatStateOf(0f)
  private var grabbedAt = 0

  /** Pixels to push the dragged card from where the list currently lays it out. */
  fun offsetOf(id: String): Float = if (id != dragging) 0f else grabbedAt + travelled - layoutOffset(id)

  fun start(id: String, current: List<String>) {
    val info = list.layoutInfo.visibleItemsInfo.firstOrNull { hostOfKey(it.key) == id } ?: return
    dragging = id
    order = current
    grabbedAt = info.offset
    travelled = 0f
  }

  fun drag(delta: Float) {
    val id = dragging ?: return
    travelled += delta
    order = order?.let { current -> swapTarget(id, current)?.let { moveId(current, id, it) } ?: current }
  }

  /** The index to swap the dragged card into once its middle passes a neighbour's middle, else null. */
  private fun swapTarget(id: String, order: List<String>): Int? {
    val items = list.layoutInfo.visibleItemsInfo
    // One span per host: the top and bottom of its run of items, as far as it is on screen.
    val spans = items.groupBy { hostOfKey(it.key) }.mapValues { (_, rows) ->
      rows.minOf { it.offset } to rows.maxOf { it.offset + it.size }
    }
    val mine = spans[id] ?: return null
    val top = mine.first
    // A card is several items tall; the swap happens when its middle passes a neighbour's.
    val centre = grabbedAt + travelled + (mine.second - top) / 2f
    val over = items.firstOrNull { item ->
      val other = hostOfKey(item.key)
      val span = other?.takeIf { it != id && it in order }?.let(spans::get)
      span != null && crossed(span, top, centre)
    }
    return over?.let { item -> hostOfKey(item.key)?.let(order::indexOf) }
  }

  /** Whether the dragged card's middle has passed a neighbour's middle, from the side it is on. */
  private fun crossed(span: Pair<Int, Int>, draggedTop: Int, centre: Float): Boolean {
    // Passing a neighbour's edge instead would flip back and forth when the heights differ.
    val middle = (span.first + span.second) / 2f
    return if (span.first > draggedTop) centre > middle else centre < middle
  }

  /** Lets go; [order] stays until [settle] sees the engine agree. */
  fun end() {
    val id = dragging ?: return
    dragging = null
    order?.let { onDrop(id, beforeIdOf(it, id)) }
  }

  /** The engine's order caught up (or never will): stop overriding it. */
  fun settle() {
    if (dragging == null) order = null
  }

  private fun layoutOffset(id: String): Int = list.layoutInfo.visibleItemsInfo.firstOrNull {
    hostOfKey(it.key) == id
  }?.offset ?: grabbedAt
}
