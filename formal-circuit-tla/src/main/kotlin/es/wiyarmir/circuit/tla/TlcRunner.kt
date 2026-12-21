package es.wiyarmir.circuit.tla

import arrow.core.Either
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.writeText

/** One state in a parsed TLC counterexample trace. */
public data class TlcTraceState(
  /** 1-based TLC state number. */
  public val index: Int,
  /** Action label printed by TLC (e.g. `Initial predicate` or `Submit`), if present. */
  public val action: String?,
  /** Raw TLA+ variable assignments (`varName -> valueExpr`) printed for this state. */
  public val assignments: Map<String, String>,
)

/** Result of running the TLA+ model checker (TLC) on a specification. */
public sealed interface TlcResult {
  /** Combined stdout and stderr produced by TLC. */
  public val output: String

  /** Exit code returned by the TLC JVM process. */
  public val exitCode: Int

  /** Non-passing TLC result ([SafetyViolated], [LivenessViolated], or [Error]). */
  public sealed interface Failed : TlcResult

  /** Converts this result into an Arrow [Either]: [Either.Right] on [Passed], [Either.Left] otherwise. */
  public fun toEither(): Either<Failed, Passed> = when (this) {
    is Passed -> Either.Right(this)
    is Failed -> Either.Left(this)
  }

  /** Returns this result as [Passed], or throws an [AssertionError] with TLC's diagnostic output. */
  public fun assertPassed(): Passed = when (this) {
    is Passed -> this
    is SafetyViolated -> throw AssertionError("TLC safety violation ($violatedProperty):\n$output")
    is LivenessViolated -> throw AssertionError("TLC liveness violation:\n$output")
    is Error -> throw AssertionError("TLC error ($reason):\n$output")
  }

  /** Model checking completed with zero invariant, deadlock, or temporal violations. */
  public class Passed(
    public val distinctStates: Long?,
    override val output: String,
    override val exitCode: Int,
  ) : TlcResult

  /** TLC found a counterexample violating a safety invariant or deadlock check. */
  public class SafetyViolated(
    public val violatedProperty: String?,
    override val output: String,
    override val exitCode: Int,
    public val trace: List<TlcTraceState> = emptyList(),
  ) : Failed

  /** TLC found a counterexample violating a temporal (liveness) property. */
  public class LivenessViolated(
    override val output: String,
    override val exitCode: Int,
    public val trace: List<TlcTraceState> = emptyList(),
  ) : Failed

  /** TLC failed to parse, configure, or evaluate the specification. */
  public class Error(
    public val reason: String,
    override val output: String,
    override val exitCode: Int,
  ) : Failed
}

/** Result of finite-prefix trace conformance checking against a TLA+ specification. */
public sealed interface TraceConformanceResult {
  /** Full TLC output for diagnostics. */
  public val output: String

  /** Non-accepted trace conformance result ([Rejected] or [Error]). */
  public sealed interface Failed : TraceConformanceResult

  /** Converts this result into an Arrow [Either]: [Either.Right] on [Accepted], [Either.Left] otherwise. */
  public fun toEither(): Either<Failed, Accepted> = when (this) {
    is Accepted -> Either.Right(this)
    is Failed -> Either.Left(this)
  }

  /** Returns this result as [Accepted], or throws an [AssertionError] with TLC's diagnostic output. */
  public fun assertAccepted(): Accepted = when (this) {
    is Accepted -> this
    is Rejected -> throw AssertionError("Trace rejected by TLA+ specification:\n$output")
    is Error -> throw AssertionError("Trace conformance error ($reason):\n$output")
  }

  /**
   * TLC found a concrete witness path in the specification matching every recorded observation from
   * index 0 through the final observation.
   *
   * Note: finite-prefix compatibility confirms the spec can produce this trace; it does not prove
   * implementation liveness or cover unrecorded behaviors.
   */
  public class Accepted(
    public val stepsMatched: Int,
    override val output: String,
  ) : TraceConformanceResult

  /** TLC exhausted the constrained product without reaching the final trace index. */
  public class Rejected(
    override val output: String,
  ) : Failed

  /** TLC failed with a syntax or runtime error while checking the trace wrapper. */
  public class Error(
    public val reason: String,
    override val output: String,
  ) : Failed
}

/**
 * Invokes a pinned `tla2tools.jar` via a child JVM process to run TLC model checking and finite-prefix
 * trace conformance.
 */
public class TlcRunner(
  private val tla2toolsJar: Path,
  private val javaBinary: Path = defaultJavaBinary(),
) {
  init {
    require(tla2toolsJar.exists()) { "tla2tools.jar not found at $tla2toolsJar" }
  }

  /** Runs TLC on [specFile] with [cfgFile]. */
  public fun check(
    specFile: Path,
    cfgFile: Path,
    checkDeadlock: Boolean = true,
  ): TlcResult {
    val workDir = Files.createTempDirectory("formal-circuit-tlc")
    try {
      val metaDir = workDir.resolve("meta")
      val contractsDir = workDir.resolve("contracts")
      Files.createDirectories(metaDir)
      BundledTlaContracts.stageTo(contractsDir)
      val args = buildList {
        add(javaBinary.toString())
        add("-XX:+UseParallelGC")
        add("-DTLA-Library=${contractsDir.toAbsolutePath()}")
        add("-cp")
        add(tla2toolsJar.toAbsolutePath().toString())
        add("tlc2.TLC")
        if (!checkDeadlock) add("-deadlock")
        add("-workers")
        add("1")
        add("-cleanup")
        add("-metadir")
        add(metaDir.toString())
        add("-config")
        add(cfgFile.toAbsolutePath().toString())
        add(specFile.toAbsolutePath().toString())
      }
      val process = ProcessBuilder(args)
        .directory(specFile.toAbsolutePath().parent.toFile())
        .redirectErrorStream(true)
        .start()
      val output = process.inputStream.bufferedReader().readText()
      val exitCode = process.waitFor()
      return parseTlcResult(output, exitCode)
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  /**
   * Checks whether [traceLiteral] (a TLA+ sequence expression, e.g. `<< [a |-> 0], [a |-> 1] >>`) is a
   * reachable finite prefix of [baseModule] located in [specDir].
   *
   * Generates a product specification with an explicit observation index `traceIdx \in 1..Len(Trace)`
   * and asks TLC to check `INVARIANT TraceNotComplete == traceIdx < Len(Trace)`. A trace is accepted
   * **only** if TLC produces a concrete witness reaching `traceIdx = Len(Trace)` (preventing vacuous passes).
   */
  public fun validateTrace(
    specDir: Path,
    baseModule: String,
    traceLiteral: String,
    traceLength: Int,
    observationExpr: String,
    initPred: String = "Init",
    nextPred: String = "Next",
  ): TraceConformanceResult {
    require(traceLength >= 1) { "traceLength must be at least 1" }
    val workDir = Files.createTempDirectory("formal-circuit-trace")
    try {
      // Copy base .tla modules so TLC resolves EXTENDS cleanly in an isolated directory.
      Files.list(specDir).use { stream ->
        stream.filter { it.toString().endsWith(".tla") }.forEach { src ->
          Files.copy(src, workDir.resolve(src.fileName))
        }
      }
      val wrapperName = "${baseModule}TraceCheck"
      val wrapperTla = workDir.resolve("$wrapperName.tla")
      val wrapperCfg = workDir.resolve("$wrapperName.cfg")
      wrapperTla.writeText(
        """
        ---- MODULE $wrapperName ----
        EXTENDS $baseModule, Sequences, Naturals

        VARIABLE traceIdx

        Trace == $traceLiteral

        ASSUME Len(Trace) = $traceLength

        Obs == $observationExpr

        TraceInit ==
          /\ $initPred
          /\ traceIdx = 1
          /\ Obs = Trace[1]

        TraceNext ==
          /\ traceIdx < Len(Trace)
          /\ $nextPred
          /\ traceIdx' = traceIdx + 1
          /\ Obs' = Trace[traceIdx']

        TraceNotComplete == traceIdx < Len(Trace)
        ====
        """.trimIndent() + "\n",
      )
      wrapperCfg.writeText(
        """
        INIT TraceInit
        NEXT TraceNext
        INVARIANT TraceNotComplete
        """.trimIndent() + "\n",
      )
      return when (val r = check(wrapperTla, wrapperCfg, checkDeadlock = false)) {
        is TlcResult.SafetyViolated -> {
          if (r.violatedProperty == "TraceNotComplete") {
            TraceConformanceResult.Accepted(stepsMatched = traceLength, output = r.output)
          } else {
            TraceConformanceResult.Error("Unexpected safety violation: ${r.violatedProperty}", r.output)
          }
        }

        is TlcResult.Passed -> TraceConformanceResult.Rejected(r.output)

        is TlcResult.LivenessViolated -> TraceConformanceResult.Error("Unexpected liveness violation", r.output)

        is TlcResult.Error -> TraceConformanceResult.Error(r.reason, r.output)
      }
    } finally {
      workDir.toFile().deleteRecursively()
    }
  }

  private fun parseTlcResult(output: String, exitCode: Int): TlcResult {
    val distinct = DISTINCT_STATES_RE.find(output)?.groupValues?.get(1)?.replace(",", "")?.toLongOrNull()
    val invariantMatch = INVARIANT_VIOLATED_RE.find(output)
    return when {
      exitCode == 0 && output.contains("Model checking completed. No error has been found.") ->
        TlcResult.Passed(distinct, output, exitCode)

      exitCode == EXIT_VIOLATION_SAFETY && invariantMatch != null ->
        TlcResult.SafetyViolated(invariantMatch.groupValues[1], output, exitCode, parseCounterexampleTrace(output))

      exitCode == EXIT_VIOLATION_DEADLOCK && output.contains("Error: Deadlock reached.") ->
        TlcResult.SafetyViolated("Deadlock", output, exitCode, parseCounterexampleTrace(output))

      exitCode == EXIT_VIOLATION_LIVENESS && output.contains("Error: Temporal properties were violated.") ->
        TlcResult.LivenessViolated(output, exitCode, parseCounterexampleTrace(output))

      else -> TlcResult.Error("TLC exited with code $exitCode", output, exitCode)
    }
  }

  public companion object {
    private const val EXIT_VIOLATION_DEADLOCK = 11
    private const val EXIT_VIOLATION_SAFETY = 12
    private const val EXIT_VIOLATION_LIVENESS = 13
    private val DISTINCT_STATES_RE = Regex("""([\d,]+) distinct states found""")
    private val INVARIANT_VIOLATED_RE =
      Regex("""Error: Invariant (\w+) is violated(?:\.| by the initial state:)""")
    private val INITIAL_VIOLATION_RE =
      Regex("""Error: Invariant \w+ is violated by the initial state:""")
    private val STATE_HEADER_RE = Regex("""^State (\d+):(?:\s+<([^>]+)>)?(.*)$""")
    private val LASSO_BACK_RE = Regex("""^Back to state \d+.*$""")
    private val ASSIGNMENT_RE = Regex("""^(?:/\\\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$""")

    /** Parses TLC's `State N: <Action>` counterexample blocks into typed [TlcTraceState] entries. */
    public fun parseCounterexampleTrace(output: String): List<TlcTraceState> {
      val states = mutableListOf<TlcTraceState>()
      var currentIdx: Int? = null
      var currentAction: String? = null
      var currentMap = linkedMapOf<String, String>()
      var lastVar: String? = null

      fun flush() {
        val idx = currentIdx ?: return
        states += TlcTraceState(idx, currentAction, currentMap.toMap())
        currentIdx = null
        currentAction = null
        currentMap = linkedMapOf()
        lastVar = null
      }

      for (rawLine in output.lineSequence()) {
        val trimmed = rawLine.trim()
        val header = STATE_HEADER_RE.matchEntire(trimmed)
        when {
          INITIAL_VIOLATION_RE.containsMatchIn(trimmed) -> {
            flush()
            currentIdx = 1
            currentAction = "Initial predicate"
          }

          LASSO_BACK_RE.matches(trimmed) -> flush()

          header != null -> {
            flush()
            val tail = header.groupValues[3].trim()
            if (tail != "Stuttering") {
              currentIdx = header.groupValues[1].toInt()
              currentAction = header.groupValues[2].takeIf { it.isNotBlank() }
            }
          }

          currentIdx == null -> Unit

          trimmed.isEmpty() -> flush()

          else -> {
            val assign = ASSIGNMENT_RE.matchEntire(trimmed)
            if (assign != null) {
              val key = assign.groupValues[1]
              currentMap[key] = assign.groupValues[2].trim()
              lastVar = key
            } else {
              val prev = lastVar
              if (prev != null) {
                val existing = currentMap[prev].orEmpty()
                currentMap[prev] = if (existing.isEmpty()) trimmed else "$existing $trimmed"
              }
            }
          }
        }
      }
      flush()
      return states
    }

    /** Resolves `tla2tools.jar` from system property `formalCircuit.tla2toolsJar`. */
    public fun fromSystemProperty(): TlcRunner {
      val path = checkNotNull(System.getProperty("formalCircuit.tla2toolsJar")) {
        "System property formalCircuit.tla2toolsJar is not set"
      }
      return TlcRunner(Path.of(path))
    }

    private fun defaultJavaBinary(): Path =
      Path.of(System.getProperty("java.home"), "bin", "java")
  }
}
