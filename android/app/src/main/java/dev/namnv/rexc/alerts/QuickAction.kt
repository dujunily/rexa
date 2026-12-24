package dev.namnv.rexc.alerts

import uniffi.rexc_ffi.AlertKind

/** A one-tap answer on a notification. [raw] sends [text] as is, without Enter. */
internal enum class QuickAction(val label: String, val text: String, val raw: Boolean) {
  // The button labels are the notification's own words, in Chinese like the rest of it; Esc is
  // a key name, so it stays as printed on keyboards.
  Yes("允许", "y", raw = false),
  No("拒绝", "n", raw = false),
  Esc("Esc", "\u001b", raw = true),
}

/** Only a permission prompt has an obvious yes/no; questions and auth need real text. */
internal fun quickActionsFor(kind: AlertKind): List<QuickAction> =
  if (kind is AlertKind.Blocked && kind.kind == "permission") QuickAction.entries else emptyList()
