package es.wiyarmir.circuit.tla

import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TlcTraceConformanceTest {
  private val runner = TlcRunner.fromSystemProperty()
  private val specDir: Path = Path.of(
    checkNotNull(javaClass.getResource("/tla/QuoteConfirm.tla")).toURI(),
  ).parent

  @Test
  fun `QuoteConfirm TLA+ spec satisfies safety and fair liveness`() {
    val result = runner.check(
      specFile = specDir.resolve("QuoteConfirm.tla"),
      cfgFile = specDir.resolve("QuoteConfirm.cfg"),
    )
    val passed = assertIs<TlcResult.Passed>(result, result.output)
    println("TLC QuoteConfirm: distinctStates=${passed.distinctStates}")
    assertTrue((passed.distinctStates ?: 0L) > 0L)
  }

  @Test
  fun `SignOutStore TLA+ spec satisfies safety and fair liveness`() {
    val result = runner.check(
      specFile = specDir.resolve("SignOutStore.tla"),
      cfgFile = specDir.resolve("SignOutStore.cfg"),
    )
    val passed = assertIs<TlcResult.Passed>(result, result.output)
    println("TLC SignOutStore: distinctStates=${passed.distinctStates}")
    assertTrue((passed.distinctStates ?: 0L) > 0L)
  }

  @Test
  fun `valid QuoteConfirm trace is accepted with explicit reachability witness`() {
    val trace = """
      <<
        [price |-> 0, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> FALSE, done |-> TRUE, orderPrice |-> 100]
      >>
    """.trimIndent()
    val result = runner.validateTrace(
      specDir = specDir,
      baseModule = "QuoteConfirm",
      traceLiteral = trace,
      traceLength = 5,
      observationExpr = "[price |-> price, submitting |-> submitting, done |-> done, orderPrice |-> orderPrice]",
    )
    val accepted = assertIs<TraceConformanceResult.Accepted>(result, result.output)
    assertTrue(accepted.stepsMatched == 5)
  }

  @Test
  fun `impossible QuoteConfirm trace (order at unshown price 105) is rejected`() {
    val impossibleTrace = """
      <<
        [price |-> 0, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> FALSE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 100, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> TRUE, done |-> FALSE, orderPrice |-> 0],
        [price |-> 105, submitting |-> FALSE, done |-> TRUE, orderPrice |-> 105]
      >>
    """.trimIndent()
    val result = runner.validateTrace(
      specDir = specDir,
      baseModule = "QuoteConfirm",
      traceLiteral = impossibleTrace,
      traceLength = 5,
      observationExpr = "[price |-> price, submitting |-> submitting, done |-> done, orderPrice |-> orderPrice]",
    )
    assertIs<TraceConformanceResult.Rejected>(result, result.output)
  }

  @Test
  fun `valid SignOutStore trace is accepted and late-write-after-signout trace is rejected`() {
    val validTrace = """
      <<
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-2", signedOut |-> FALSE],
        [stored |-> "none", signedOut |-> TRUE]
      >>
    """.trimIndent()
    val obs = "[stored |-> stored, signedOut |-> signedOut]"
    assertIs<TraceConformanceResult.Accepted>(
      runner.validateTrace(specDir, "SignOutStore", validTrace, 5, obs),
    )

    val impossibleLateWrite = """
      <<
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "token-1", signedOut |-> FALSE],
        [stored |-> "none", signedOut |-> TRUE],
        [stored |-> "token-2", signedOut |-> TRUE]
      >>
    """.trimIndent()
    assertIs<TraceConformanceResult.Rejected>(
      runner.validateTrace(specDir, "SignOutStore", impossibleLateWrite, 4, obs),
    )
  }

  @Test
  fun `singleton initial-state trace is accepted and mismatched traceLength returns Error`() {
    val singleObs = """<< [stored |-> "token-1", signedOut |-> FALSE] >>"""
    val obs = "[stored |-> stored, signedOut |-> signedOut]"
    val accepted = assertIs<TraceConformanceResult.Accepted>(
      runner.validateTrace(specDir, "SignOutStore", singleObs, 1, obs),
    )
    assertTrue(accepted.stepsMatched == 1)

    assertIs<TraceConformanceResult.Error>(
      runner.validateTrace(specDir, "SignOutStore", singleObs, 5, obs),
    )
  }
}
