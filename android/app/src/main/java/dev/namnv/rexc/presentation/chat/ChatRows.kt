@file:Suppress("TooManyFunctions") // the grouping rules and their lookups, one small function each

package dev.namnv.rexc.presentation.chat

import androidx.compose.runtime.Immutable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The conversation as the timeline draws it, with HerdrChat's grouping: a run of tool calls and
 * thinking folds into one summary line (always visible), a subagent or a workflow is its own
 * card, a slash command's output is a note, and a `!` shell command sits with its output.
 *
 * The rules are HerdrChat's `threadItems`: a run continues through assistant thinking/tool calls
 * and their results and ends at anything a person reads — text, a picture, their own message, a
 * note or a shell line. Results pair with their calls by tool-use id, else with the oldest
 * unpaired call.
 */
internal sealed interface TimelineRow {
  val key: String

  data class User(val item: ChatItem) : TimelineRow {
    override val key get() = item.id
  }

  data class Echo(val echo: ChatEcho) : TimelineRow {
    override val key get() = echo.id
  }

  data class Agent(val item: ChatItem) : TimelineRow {
    override val key get() = item.id
  }

  /** A slash command's own output, centred like a note rather than said by either side. */
  data class Note(val item: ChatItem) : TimelineRow {
    override val key get() = item.id
  }

  /** A `!` shell command and what it printed; either half may be missing. */
  data class Shell(val command: ChatItem?, val output: ChatItem?) : TimelineRow {
    override val key get() = command?.id ?: output?.id ?: "shell"
  }

  data class Tools(override val key: String, val runKey: String, val calls: List<ToolCall>, val thoughts: Int) :
    TimelineRow

  /** A shell command the agent ran, on its own line so the commands stay readable. */
  data class Command(val call: ToolCall) : TimelineRow {
    override val key get() = call.key
  }

  data class Subagent(val call: ToolCall, val notice: ChatItem?) : TimelineRow {
    override val key get() = call.key
  }

  data class Workflow(val call: ToolCall, val notice: ChatItem?) : TimelineRow {
    override val key get() = call.key
  }

  /** An `AskUserQuestion`: the questions and, once answered, the person's choices. */
  data class Question(val call: ToolCall) : TimelineRow {
    override val key get() = call.key
  }

  /** What the agent is doing right now: a working line and its in-progress answer, if readable. */
  data class Activity(val preview: String?) : TimelineRow {
    override val key get() = ACTIVITY_KEY
  }
}

internal const val ACTIVITY_KEY = "rexc:activity"

/** A tool run that starts the list, its first calls trimmed as the conversation window slides. */
internal const val HEAD_RUN_KEY = "tools:head"

/** The kinds that mark where a turn stands: a message, work being done, or the turn's end. */
private const val TURN_END = "turn_end"
private val TURN_MARKS = setOf("user", "assistant", "thinking", "tool", "result", TURN_END)

/**
 * Whether the transcript says the agent is still working on a turn: true after a message or
 * any work and false once the turn's end mark (`turn_end`) is the last thing recorded. Null
 * when the transcript carries no end marks at all (an older transcript), so the caller can
 * fall back to the pane's program status.
 */
internal fun transcriptWorking(items: List<ChatItem>): Boolean? {
  val last = items.lastOrNull { it.kind in TURN_MARKS }?.kind
  return if (items.any { it.kind == TURN_END }) last != TURN_END else null
}

internal enum class ToolKind { COMMAND, EDIT, READ, SEARCH, FETCH, TODO, QUESTION, AGENT, WORKFLOW, TOOL }

/** One call in a run: what it was, its arguments as sent, and what it returned once known. */
@Immutable
internal data class ToolCall(
  val key: String,
  val id: String?,
  val name: String,
  val kind: ToolKind,
  val inputJson: String?,
  val result: String?,
  val failed: Boolean,
  /** Pictures the call returned (Claude Code 2.1.351 draws an image a Read returned inline). */
  val images: List<ChatImage> = emptyList(),
)

internal data class ToolLine(val verb: String, val detail: String)

/** The timeline rows for [items], in transcript order. */
internal fun timelineRows(items: List<ChatItem>): List<TimelineRow> = Grouper().rows(items)

/** The grouping state for one pass: the run being built, the calls awaiting results, notices. */
private class Grouper {
  private val specs = mutableListOf<Spec>()
  private val open = HashMap<String, Call>()
  private val unmatched = ArrayDeque<Call>()
  private val notices = HashMap<String, ChatItem>()
  private var run: RunSpec? = null
  private var shell: ShellSpec? = null

  fun rows(items: List<ChatItem>): List<TimelineRow> {
    for (item in items) feed(item)
    flush()
    return specs.map { it.row(notices) }
  }

  private fun feed(item: ChatItem) {
    // A shell command's output is its transcript's very next line or none at all.
    if (item.kind != "shellout") shell = null
    when (item.kind) {
      "thinking" -> runFor(item.id).thoughts += 1
      "tool" -> onTool(item)
      "result" -> onResult(item)
      "notice" -> item.toolUseId?.let { notices[it] = item }
      "note" -> {
        flush()
        specs += NoteSpec(item)
      }
      "shell" -> onShell(item)
      "shellout" -> onShellOutput(item)
      "user" -> {
        flush()
        specs += UserSpec(item)
      }
      "assistant" -> {
        flush()
        specs += AgentSpec(item)
      }
      else -> Unit
    }
  }

  private fun onTool(item: ChatItem) {
    val call = Call(item)
    if (call.kind == ToolKind.AGENT || call.kind == ToolKind.WORKFLOW) {
      // Delegated work is a card of its own, never a line in "called N tools".
      flush()
      specs += if (call.kind == ToolKind.AGENT) SubagentSpec(call) else WorkflowSpec(call)
    } else if (call.kind == ToolKind.QUESTION) {
      // A question and the answer given to it are what the person looks for in the history.
      flush()
      specs += QuestionSpec(call)
    } else if (call.kind == ToolKind.COMMAND) {
      // A shell-heavy session is read through its commands: each gets its own line, the way the
      // terminal shows them, instead of folding into "ran N commands" with nothing to read. A
      // thought that only led up to the command goes with it, not on a line of its own.
      flush(dropThoughtsOnly = true)
      specs += CommandSpec(call)
    } else {
      runFor(item.id).calls += call
    }
    if (call.id != null) open[call.id] = call else unmatched.addLast(call)
  }

  private fun onResult(item: ChatItem) {
    val call = item.toolUseId?.let { open[it] } ?: unmatched.removeFirstOrNull() ?: return
    call.result = item.text
    call.failed = call.failed || item.isError
    call.images = item.images
    if (call.id != null) open.remove(call.id)
  }

  private fun onShell(item: ChatItem) {
    flush()
    val spec = ShellSpec(command = item)
    shell = spec
    specs += spec
  }

  private fun onShellOutput(item: ChatItem) {
    val current = shell
    if (current != null &&
      current.output == null
    ) {
      current.output = item
    } else {
      specs += ShellSpec(command = null, output = item)
    }
    shell = null
  }

  /** Ends the run being built. A run of thoughts with no calls is kept for prose that follows
   *  (a thought on its own is still activity), unless [dropThoughtsOnly] says the next row is
   *  a command that carries its lead-up itself. */
  private fun flush(dropThoughtsOnly: Boolean = false) {
    val current = run ?: return
    if (current.calls.isNotEmpty() || (current.thoughts > 0 && !dropThoughtsOnly)) specs += current
    run = null
  }

  private fun runFor(key: String): RunSpec {
    // A run with nothing before it starts the list: the window trims its oldest items, so its
    // first call changes as it grows. It is named for being the head, which stays stable.
    val current = run ?: RunSpec(head = specs.isEmpty()).also { run = it }
    current.lastKey = key
    return current
  }
}

private sealed interface Spec {
  fun row(notices: Map<String, ChatItem>): TimelineRow
}

private class Call(val item: ChatItem) {
  val key: String = item.id
  val id: String? = item.toolUseId
  val name: String = item.tool ?: ""
  val kind: ToolKind = toolKind(name)
  val inputJson: String? = item.inputJson
  var result: String? = null
  var failed: Boolean = item.isError
  var images: List<ChatImage> = emptyList()

  fun build(): ToolCall = ToolCall(key, id, name, kind, inputJson, result, failed, images)
}

private class RunSpec(val head: Boolean = false) : Spec {
  val calls = mutableListOf<Call>()
  var thoughts = 0
  var lastKey = ""

  override fun row(notices: Map<String, ChatItem>): TimelineRow {
    val built = calls.map(Call::build)
    // The list's identity names the run by its last call; its open state by its first, which
    // stays stable while a live run grows (or by being the head while the window trims it).
    return TimelineRow.Tools(
      key = "tools:${lastKey.ifEmpty { built.lastOrNull()?.key.orEmpty() }}",
      runKey = if (head) HEAD_RUN_KEY else "tools:${built.firstOrNull()?.key.orEmpty()}",
      calls = built,
      thoughts = thoughts,
    )
  }
}

private class UserSpec(private val item: ChatItem) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.User(item)
}

private class AgentSpec(private val item: ChatItem) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.Agent(item)
}

private class NoteSpec(private val item: ChatItem) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.Note(item)
}

private class ShellSpec(val command: ChatItem?, var output: ChatItem? = null) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.Shell(command, output)
}

private class SubagentSpec(private val call: Call) : Spec {
  override fun row(notices: Map<String, ChatItem>): TimelineRow {
    val built = call.build()
    return TimelineRow.Subagent(built, built.id?.let(notices::get))
  }
}

private class WorkflowSpec(private val call: Call) : Spec {
  override fun row(notices: Map<String, ChatItem>): TimelineRow {
    val built = call.build()
    return TimelineRow.Workflow(built, built.id?.let(notices::get))
  }
}

private class QuestionSpec(private val call: Call) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.Question(call.build())
}

private class CommandSpec(private val call: Call) : Spec {
  override fun row(notices: Map<String, ChatItem>) = TimelineRow.Command(call.build())
}

/** One asked question and the choice the person made, when they made one. */
@Immutable
internal data class AskedQuestion(val question: String, val answer: String?)

private val ANSWER_PAIR = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

/**
 * What an `AskUserQuestion` asked and what was answered. The questions come from the call's
 * own input; the answers from the tool result, which Claude writes as
 * `"question"="answer"` pairs in one sentence ("Your questions have been answered: …" or
 * "The user answered: …"). A question with no result yet is shown unanswered.
 */
internal fun askedQuestions(call: ToolCall): List<AskedQuestion> {
  val pairs = answerPairs(call.result)
  val asked = questionTexts(call.inputJson)
  // Answers land in the order the questions were asked. When the counts disagree (a result
  // that names a question differently from the call), the result's own pairs are the answers.
  return when {
    asked.isEmpty() -> pairs.map { AskedQuestion(it.first, it.second) }
    pairs.isEmpty() -> asked.map { AskedQuestion(it, null) }
    asked.size == pairs.size -> asked.mapIndexed { i, q -> AskedQuestion(q, pairs[i].second) }
    else -> pairs.map { AskedQuestion(it.first, it.second) }
  }
}

/** The `"q"="a"` pairs out of an `AskUserQuestion` result, unescaping the quotes inside. */
internal fun answerPairs(result: String?): List<Pair<String, String>> {
  if (result.isNullOrBlank()) return emptyList()
  return ANSWER_PAIR.findAll(result).map { m ->
    unescapeQuotes(m.groupValues[1]) to unescapeQuotes(m.groupValues[2])
  }.toList()
}

private fun unescapeQuotes(text: String): String = text.replace("\\\"", "\"")

/** The questions an `AskUserQuestion` input carries, one string per question. */
private fun questionTexts(inputJson: String?): List<String> {
  val root = inputJson?.takeIf(String::isNotBlank)
    ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
  val questions = root?.get("questions") as? JsonArray
  return if (questions == null) {
    listOfNotNull(inputField(inputJson, "question"))
  } else {
    questions.mapNotNull { element ->
      val obj = element as? JsonObject
      (obj?.get("question") as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    }
  }
}

/** "Ran 13 commands · edited 2 files · called 6 tools · 3 failed", from HerdrChat. */
internal fun toolRunSummary(calls: List<ToolCall>, thoughts: Int): String {
  // Cards of their own (a subagent, a workflow, an answered question) are not lines of a run.
  val counted = calls.filter {
    it.kind != ToolKind.AGENT && it.kind != ToolKind.WORKFLOW && it.kind != ToolKind.QUESTION
  }
  fun count(kind: ToolKind) = counted.count { it.kind == kind }
  fun plural(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"
  val edited = counted.filter { it.kind == ToolKind.EDIT }.map { editedPath(it) ?: it.key }.distinct().size
  val failed = counted.count { it.failed }
  val parts = listOfNotNull(
    thoughts.takeIf { it > 0 }?.let { if (it == 1) "thought" else "thought $it times" },
    edited.takeIf { it > 0 }?.let { "edited ${plural(it, "file", "files")}" },
    count(ToolKind.READ).takeIf { it > 0 }?.let { "read ${plural(it, "file", "files")}" },
    count(ToolKind.SEARCH).takeIf { it > 0 }?.let { "searched ${plural(it, "time", "times")}" },
    count(ToolKind.FETCH).takeIf { it > 0 }?.let { "fetched ${plural(it, "page", "pages")}" },
    count(ToolKind.TODO).takeIf { it > 0 }?.let { "updated todos" },
    count(ToolKind.TOOL).takeIf { it > 0 }?.let { "called ${plural(it, "tool", "tools")}" },
    failed.takeIf { it > 0 }?.let { "$it failed" },
  )
  val line = parts.joinToString(" · ")
  return line.replaceFirstChar { it.uppercaseChar() }
}

/** The word a call's row leads with, and what follows it. [cwd] makes a path read like the desktop. */
internal fun toolCallLine(call: ToolCall, cwd: String = ""): ToolLine =
  ToolLine(toolCallVerb(call), toolCallDetail(call, cwd))

private fun toolCallVerb(call: ToolCall): String = when (call.kind) {
  ToolKind.COMMAND -> "Run"
  // Claude Code's own name for an edit is Update; a whole-file write keeps its own.
  ToolKind.EDIT -> if (call.name.lowercase() == "write") "Write" else "Update"
  ToolKind.READ -> "Read"
  ToolKind.SEARCH -> "Search"
  ToolKind.FETCH -> "Fetch"
  ToolKind.TODO -> "Todo"
  ToolKind.QUESTION -> "Ask"
  ToolKind.AGENT -> "Agent"
  ToolKind.WORKFLOW -> "Workflow"
  ToolKind.TOOL -> if (call.name.startsWith("mcp__")) "MCP" else "Tool"
}

@Suppress("CyclomaticComplexMethod") // a lookup table of tool kinds, one branch each
private fun toolCallDetail(call: ToolCall, cwd: String): String {
  fun field(name: String) = inputField(call.inputJson, name)
  return when (call.kind) {
    ToolKind.COMMAND -> field("command") ?: field("cmd") ?: call.inputJson.orEmpty()
    ToolKind.EDIT -> displayPath(editedPath(call), cwd) ?: call.inputJson.orEmpty()
    ToolKind.READ -> displayPath(field("file_path") ?: field("path"), cwd) ?: call.inputJson.orEmpty()
    ToolKind.SEARCH -> field("pattern") ?: field("query") ?: call.inputJson.orEmpty()
    ToolKind.FETCH -> field("url") ?: call.inputJson.orEmpty()
    ToolKind.TODO -> "updated the list"
    ToolKind.QUESTION -> field("question") ?: "a question"
    ToolKind.AGENT -> field("description") ?: field("subagent_type") ?: call.inputJson.orEmpty()
    ToolKind.WORKFLOW -> field("name") ?: "a workflow"
    ToolKind.TOOL -> toolLabel(call.name)
  }
}

/**
 * A file path as the desktop names it: relative to the conversation's directory, so a long
 * absolute path does not drown the verb beside it.
 */
internal fun displayPath(path: String?, cwd: String): String? {
  if (path == null) return null
  val dir = cwd.trim().trimEnd('/')
  return if (dir.isNotEmpty() && path.startsWith("$dir/")) path.removePrefix("$dir/") else path
}

internal fun toolKind(name: String): ToolKind {
  val key = name.lowercase()
  return when {
    key in COMMAND_TOOLS -> ToolKind.COMMAND
    key in EDIT_TOOLS -> ToolKind.EDIT
    key == "read" || key == "read_file" || key == "view_file" -> ToolKind.READ
    key in SEARCH_TOOLS -> ToolKind.SEARCH
    key in FETCH_TOOLS -> ToolKind.FETCH
    key in TODO_TOOLS -> ToolKind.TODO
    key == "askuserquestion" || key == "ask_question" -> ToolKind.QUESTION
    key == "agent" || key == "task" -> ToolKind.AGENT
    key == "workflow" -> ToolKind.WORKFLOW
    else -> ToolKind.TOOL
  }
}

/** The file a call edits or reads, when its input names one. */
internal fun editedPath(call: ToolCall): String? = inputField(call.inputJson, "file_path")
  ?: inputField(call.inputJson, "notebook_path")
  ?: inputField(call.inputJson, "path")

/** One line of a change: ' ' kept, '-' removed, '+' added, and the file line it is, when known. */
@Immutable
internal data class DiffLine(val kind: Char, val text: String, val number: Int? = null)

/**
 * The change a call makes, read from its own input, so the phone can show the diff itself
 * instead of the tool's "file updated" receipt: Edit carries the replaced and the replacing
 * text, MultiEdit several of those, Write the whole new file. Long unchanged runs at either
 * end stay as context. The host annotates the input with the line each hunk starts at
 * (`startLine`), so the phone can number the lines as the desktop transcript does. Null for
 * calls that carry no readable change (or a cut-off input).
 */
internal fun editDiff(call: ToolCall): List<DiffLine>? {
  val root = call.inputJson?.takeIf(String::isNotBlank)
    ?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
  if (call.kind != ToolKind.EDIT || root == null) return null
  fun field(name: String) = (root[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
  fun startOf(obj: JsonObject?) = (obj?.get("startLine") as? JsonPrimitive)?.content?.toIntOrNull()
  val diff = when (call.name.lowercase()) {
    "write" -> field("content")?.let { text -> addedLines(text, startOf(root)) }
    "notebookedit" -> field("new_source")?.let { text -> newLines(text).map { DiffLine('+', it) } }
    "multiedit" -> (root["edits"] as? JsonArray)?.flatMap { element ->
      val edit = element as? JsonObject
      val old = (edit?.get("old_string") as? JsonPrimitive)?.takeIf { it.isString }?.content
      val new = (edit?.get("new_string") as? JsonPrimitive)?.takeIf { it.isString }?.content
      if (old == null || new == null) emptyList() else editLines(old, new, startOf(edit))
    }
    else -> field("old_string")?.let { old -> field("new_string")?.let { new -> editLines(old, new, startOf(root)) } }
  }
  return diff?.takeIf { it.isNotEmpty() }
}

/** A written file: every line is new, numbered from the line the host says it starts at. */
private fun addedLines(text: String, start: Int?): List<DiffLine> =
  newLines(text).mapIndexed { i, line -> DiffLine('+', line, start?.plus(i)) }

/**
 * A text's lines without the empty one a closing newline leaves behind: a file ending in `\n`
 * has as many lines as newlines, not one more.
 */
private fun newLines(text: String): List<String> = text.removeSuffix("\n").removeSuffix("\r").lines()

/**
 * One edit as diff lines: the lines both sides share at the start and the end are context, and
 * what is between them is one removed run followed by one added run. This is not a minimal
 * diff — the edit already names exactly what was replaced — but it reads like one. With
 * [start], each row carries its file line: removed rows count the old file, the others the new.
 */
private fun editLines(old: String, new: String, start: Int?): List<DiffLine> {
  val before = newLines(old)
  val after = newLines(new)
  var head = 0
  while (head < before.size && head < after.size && before[head] == after[head]) head++
  var oldEnd = before.size
  var newEnd = after.size
  while (oldEnd > head && newEnd > head && before[oldEnd - 1] == after[newEnd - 1]) {
    oldEnd--
    newEnd--
  }
  val lines = mutableListOf<DiffLine>()
  var oldNo = start
  var newNo = start
  fun bump(number: Int?) = number?.plus(1)
  fun context(text: String) {
    lines += DiffLine(' ', text, newNo)
    oldNo = bump(oldNo)
    newNo = bump(newNo)
  }
  fun removed(text: String) {
    lines += DiffLine('-', text, oldNo)
    oldNo = bump(oldNo)
  }
  fun added(text: String) {
    lines += DiffLine('+', text, newNo)
    newNo = bump(newNo)
  }
  before.take(head).forEach(::context)
  before.subList(head, oldEnd).forEach(::removed)
  after.subList(head, newEnd).forEach(::added)
  before.subList(oldEnd, before.size).forEach(::context)
  return lines
}

/**
 * One field of a call's input, as a display string. The input is JSON here (unlike HerdrChat's
 * flattened preview), so this reads it as such; AskUserQuestion's question is one level down.
 */
internal fun inputField(inputJson: String?, name: String): String? {
  val root = inputJson?.takeIf(String::isNotBlank)
    ?.let { runCatching { JSON.parseToJsonElement(it) }.getOrNull() } as? JsonObject ?: return null
  return root[name].display()
    ?: (root["questions"] as? JsonArray)?.firstOrNull()?.let { it as? JsonObject }?.get(name)?.display()
}

private fun kotlinx.serialization.json.JsonElement?.display(): String? = when (this) {
  null -> null
  is JsonPrimitive -> content.takeIf { it.isNotBlank() }
  else -> toString().takeIf { it.isNotBlank() && it != "null" }
}

/** "mcp__claude_ai_Linear__save_issue" → "Linear save_issue". */
internal fun toolLabel(name: String): String {
  if (!name.startsWith("mcp__")) return name
  val parts = name.split("__")
  val server = parts.getOrElse(1) { "" }.removePrefix("claude_ai_").replace('_', ' ')
  val tool = parts.getOrElse(2) { "" }
  return "$server $tool".trim()
}

/** Where a subagent or workflow card stands, as far as the transcript can tell. */
internal enum class DelegationState { RUNNING, DONE, FAILED }

internal fun delegationState(call: ToolCall, notice: ChatItem?): DelegationState = when {
  notice != null -> if (notice.isError) DelegationState.FAILED else DelegationState.DONE
  call.result == null -> DelegationState.RUNNING
  // A background agent's result only says it launched; its end comes as a notification.
  call.result.startsWith("Async agent launched") ||
    call.result.startsWith("Workflow launched") -> DelegationState.RUNNING
  call.failed -> DelegationState.FAILED
  else -> DelegationState.DONE
}

private val JSON = Json { ignoreUnknownKeys = true }

private val COMMAND_TOOLS = setOf(
  "bash", "bashoutput", "exec", "exec_command", "shell", "local_shell", "container.exec",
  "write_stdin", "run_terminal_command", "run_command",
)
private val EDIT_TOOLS =
  setOf("write", "edit", "multiedit", "notebookedit", "apply_patch", "search_replace", "edit_file")
private val SEARCH_TOOLS = setOf(
  "grep", "glob", "find", "ls", "websearch", "toolsearch", "web_search", "tool_search", "list_dir", "search_web",
)
private val FETCH_TOOLS = setOf("webfetch", "fetch", "web_fetch")
private val TODO_TOOLS = setOf("todowrite", "taskcreate", "taskupdate", "update_plan", "todo")
