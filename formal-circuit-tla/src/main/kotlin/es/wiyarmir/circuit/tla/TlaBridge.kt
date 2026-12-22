package es.wiyarmir.circuit.tla

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import es.wiyarmir.circuit.Transition
import java.nio.file.Path

private val TLA_IDENT_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
private val RESERVED_TLA_FIELDS = setOf(
  "_", "TRUE", "FALSE", "IF", "THEN", "ELSE", "LET", "IN", "CASE", "CHOOSE",
  "UNCHANGED", "EXTENDS", "VARIABLES", "CONSTANTS", "MODULE", "traceIdx", "Trace", "Obs",
)

/**
 * Typed TLA+ literal values for encoding Kotlin observations into TLC trace wrappers without
 * hand-formatting TLA+ strings.
 */
public sealed interface TlaValue {
  /** Renders this value as a valid TLA+ expression. */
  public fun toTla(): String

  /** A TLA+ string literal with escaping for quotes, backslashes, and common whitespace escapes. */
  public data class Str(public val value: String) : TlaValue {
    override fun toTla(): String = buildString(value.length + 2) {
      append('"')
      for (ch in value) {
        when (ch) {
          '\\' -> append("\\\\")

          '"' -> append("\\\"")

          '\n' -> append("\\n")

          '\r' -> append("\\r")

          '\t' -> append("\\t")

          else -> {
            require(ch.code >= MIN_PRINTABLE_ASCII) {
              "Unsupported control character U+%04X in TLA+ string".format(ch.code)
            }
            append(ch)
          }
        }
      }
      append('"')
    }
  }

  /** A TLA+ boolean literal (`TRUE` or `FALSE`). */
  public data class Bool(public val value: Boolean) : TlaValue {
    override fun toTla(): String = if (value) "TRUE" else "FALSE"
  }

  /**
   * A TLA+ 32-bit integer literal (TLC integers are 32-bit signed). Negative values require the
   * checked specification to extend `Integers`.
   */
  public data class Num(public val value: Long) : TlaValue {
    init {
      require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
        "TLC integer out of 32-bit range: $value"
      }
    }

    public constructor(value: Int) : this(value.toLong())

    override fun toTla(): String = value.toString()
  }

  /** A TLA+ sequence literal (`<< a, b, c >>`). */
  public data class Seq(public val elements: List<TlaValue>) : TlaValue {
    override fun toTla(): String = elements.joinToString(prefix = "<< ", postfix = " >>", separator = ", ") {
      it.toTla()
    }
  }

  /** A TLA+ finite set literal (`{ a, b, c }`). */
  public data class Set(public val elements: List<TlaValue>) : TlaValue {
    override fun toTla(): String = elements.joinToString(prefix = "{ ", postfix = " }", separator = ", ") {
      it.toTla()
    }
  }

  /** A TLA+ record literal (`[field1 |-> val1, field2 |-> val2]`). */
  public data class Record(public val fields: Map<String, TlaValue>) : TlaValue {
    init {
      require(fields.isNotEmpty()) { "TLA+ record must have at least one field" }
      fields.keys.forEach { key ->
        require(TLA_IDENT_RE.matches(key) && key !in RESERVED_TLA_FIELDS) {
          "Invalid or reserved TLA+ record field identifier: '$key'"
        }
      }
    }

    override fun toTla(): String =
      fields.entries.joinToString(prefix = "[", postfix = "]", separator = ", ") { (k, v) ->
        "$k |-> ${v.toTla()}"
      }
  }

  public companion object {
    private const val MIN_PRINTABLE_ASCII = 0x20
  }
}

/** Builds a [TlaValue.Record] from field-name / value pairs. */
public fun tlaRecord(vararg fields: Pair<String, TlaValue>): TlaValue.Record =
  TlaValue.Record(linkedMapOf(*fields))

/**
 * Validates a typed list of [TlaValue.Record] observations against [specModule] in [specDir].
 *
 * When [observationExpr] is omitted, it is derived from the first record's field names
 * (`[f1 |-> f1, f2 |-> f2]`), assuming those field names match the TLA+ state variables in [specModule].
 */
public fun TlcRunner.validateRecords(
  specDir: Path,
  specModule: String,
  trace: List<TlaValue.Record>,
  observationExpr: String? = null,
): TraceConformanceResult {
  require(trace.isNotEmpty()) { "trace must contain at least one observation" }
  val keys = trace.first().fields.keys
  require(trace.all { it.fields.keys == keys }) {
    "all trace records must declare the same fields ($keys)"
  }
  val obs = observationExpr ?: keys.joinToString(prefix = "[", postfix = "]", separator = ", ") { "$it |-> $it" }
  return validateTrace(
    specDir = specDir,
    baseModule = specModule,
    traceLiteral = TlaValue.Seq(trace).toTla(),
    traceLength = trace.size,
    observationExpr = obs,
  )
}

/**
 * Executes an Arrow [Raise] reducer from [initial] over [inputs] and records every visited state
 * (starting with [initial]) as a [TlaValue.Record] suitable for [TlcRunner.validateRecords].
 *
 * Rejected inputs (`Either.Left`) keep the current state unchanged. When [recordRejectedSteps] is
 * `true`, a stuttering observation is appended; this only matches specs whose `Next` permits a no-op
 * transition.
 */
public fun <State, Input, Effect, Rejection> recordCoreTrace(
  initial: State,
  inputs: Iterable<Input>,
  reduce: Raise<Rejection>.(State, Input) -> Transition<State, Effect>,
  observe: (State) -> TlaValue.Record,
  recordRejectedSteps: Boolean = false,
): List<TlaValue.Record> {
  val observations = mutableListOf(observe(initial))
  var state = initial
  for (input in inputs) {
    when (val outcome = either { reduce(state, input) }) {
      is Either.Right -> {
        state = outcome.value.state
        observations += observe(state)
      }

      is Either.Left -> {
        if (recordRejectedSteps) observations += observe(state)
      }
    }
  }
  return observations
}

/**
 * Collapses consecutive identical [TlaValue.Record] observations (stuttering steps) while preserving
 * the initial state and every state change. Useful when bridging Level A `recordTrace` outputs into
 * TLA+ specifications whose `Next` relation does not allow stuttering.
 */
public fun List<TlaValue.Record>.dedupStuttering(): List<TlaValue.Record> {
  if (size <= 1) return toList()
  val result = ArrayList<TlaValue.Record>(size)
  for (record in this) {
    if (result.isEmpty() || result.last() != record) {
      result += record
    }
  }
  return result
}
