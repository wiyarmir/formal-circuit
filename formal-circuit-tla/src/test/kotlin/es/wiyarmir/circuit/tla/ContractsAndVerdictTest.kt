package es.wiyarmir.circuit.tla

import arrow.core.Either
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ContractsAndVerdictTest {
  private val jar = Path.of(
    System.getProperty("formalCircuit.tla2toolsJar")
      ?: error("formalCircuit.tla2toolsJar system property not set"),
  )
  private val runner = TlcRunner(jar)

  private fun makePresenterSpec(moduleName: String, guardActiveOnComplete: Boolean): String {
    val guard = if (guardActiveOnComplete) "Presenter!CanNavigate /\\" else ""
    return """
      ---- MODULE $moduleName ----
      EXTENDS Naturals

      VARIABLES active, navCount, navigatedAfterLeave, inFlight, completions

      Presenter == INSTANCE CircuitPresenterContract
      Flight == INSTANCE SingleFlightContract

      Init ==
        /\ Presenter!ContractInit
        /\ Flight!ContractInit

      TapSubmit ==
        /\ Presenter!CanNavigate
        /\ Flight!Start
        /\ UNCHANGED <<active, navCount, navigatedAfterLeave>>

      SubmitCompletes ==
        /\ $guard Flight!Complete
        /\ Presenter!RecordNavigation

      LeaveScreen ==
        /\ Presenter!Dispose
        /\ UNCHANGED <<inFlight, completions>>

      Stutter == UNCHANGED <<active, navCount, navigatedAfterLeave, inFlight, completions>>

      Next == TapSubmit \/ SubmitCompletes \/ LeaveScreen \/ Stutter
      Spec == Init /\ [][Next]_<<active, navCount, navigatedAfterLeave, inFlight, completions>>

      Safety ==
        /\ Presenter!NoNavigateAfterLeave
        /\ Presenter!AtMostOneNavigation
        /\ Flight!AtMostOneCompletion
        /\ Flight!NeverInFlightAfterCompletion

      NeverNavigated == navCount = 0
      ====
    """.trimIndent()
  }

  @Test
  fun `bundled CircuitPresenterContract and SingleFlightContract pass 3-part pristine-fault-witness verdict`() {
    val dir = Files.createTempDirectory("formal-circuit-verdict-test")
    try {
      val safeSpec = dir.resolve("SafeFlow.tla").also { it.writeText(makePresenterSpec("SafeFlow", true)) }
      val faultSpec = dir.resolve("FaultFlow.tla").also { it.writeText(makePresenterSpec("FaultFlow", false)) }
      val safetyCfg = dir.resolve("Safety.cfg").also {
        it.writeText("SPECIFICATION Spec\nINVARIANT Safety\n")
      }
      val witnessCfg = dir.resolve("Witness.cfg").also {
        it.writeText("SPECIFICATION Spec\nINVARIANT NeverNavigated\n")
      }

      val verdict = runner.verifyContract(
        pristineSpec = safeSpec,
        pristineCfg = safetyCfg,
        faultSpec = faultSpec,
        faultCfg = safetyCfg,
        witnessCfg = witnessCfg,
        expectedFaultProperty = "Safety",
        expectedWitnessInvariant = "NeverNavigated",
      )
      val verified = assertIs<Either.Right<VerifiedContract>>(verdict).value
      assertTrue((verified.pristine.distinctStates ?: 0L) > 1L)
      assertIs<TlcResult.SafetyViolated>(verified.fault)
      assertIs<TlcResult.SafetyViolated>(verified.witness)

      // Negative control 1: passing the safe spec as fault must fail with FaultNotCaught
      val badFault = runner.verifyContract(
        pristineSpec = safeSpec,
        pristineCfg = safetyCfg,
        faultSpec = safeSpec,
        faultCfg = safetyCfg,
        witnessCfg = witnessCfg,
        expectedFaultProperty = "Safety",
        expectedWitnessInvariant = "NeverNavigated",
      )
      assertIs<ContractVerdictFailure.FaultNotCaught>(
        assertIs<Either.Left<ContractVerdictFailure>>(badFault).value,
      )

      // Negative control 2: passing an always-true invariant as witness must fail with WitnessUnreachable
      val badWitness = runner.verifyContract(
        pristineSpec = safeSpec,
        pristineCfg = safetyCfg,
        faultSpec = faultSpec,
        faultCfg = safetyCfg,
        witnessCfg = safetyCfg,
        expectedFaultProperty = "Safety",
        expectedWitnessInvariant = "NeverNavigated",
      )
      assertIs<ContractVerdictFailure.WitnessUnreachable>(
        assertIs<Either.Left<ContractVerdictFailure>>(badWitness).value,
      )
    } finally {
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `evaluateContractVerdict rejects deadlocks as fault or witness and checks expected names`() {
    val ok = TlcResult.Passed(10L, "ok", 0)
    val safetyHit = TlcResult.SafetyViolated("Safety", "violated", 12)
    val witnessHit = TlcResult.SafetyViolated("NeverNavigated", "violated", 12)
    val deadlock = TlcResult.SafetyViolated("Deadlock", "deadlock", 11)

    assertIs<Either.Right<VerifiedContract>>(
      evaluateContractVerdict(ok, safetyHit, witnessHit, "Safety", "NeverNavigated"),
    )
    assertIs<ContractVerdictFailure.FaultNotCaught>(
      assertIs<Either.Left<ContractVerdictFailure>>(
        evaluateContractVerdict(ok, deadlock, witnessHit, "Safety", "NeverNavigated"),
      ).value,
    )
    assertIs<ContractVerdictFailure.WitnessUnreachable>(
      assertIs<Either.Left<ContractVerdictFailure>>(
        evaluateContractVerdict(ok, safetyHit, deadlock, "Safety", "NeverNavigated"),
      ).value,
    )
    assertIs<ContractVerdictFailure.PristineFailed>(
      assertIs<Either.Left<ContractVerdictFailure>>(
        evaluateContractVerdict(safetyHit, safetyHit, witnessHit, "Safety", "NeverNavigated"),
      ).value,
    )
    val livenessHit = TlcResult.LivenessViolated("violated", 12)
    assertIs<Either.Right<VerifiedContract>>(
      evaluateContractVerdict(ok, livenessHit, witnessHit, expectedWitnessInvariant = "NeverNavigated", expectFaultLiveness = true),
    )
    assertIs<ContractVerdictFailure.FaultNotCaught>(
      assertIs<Either.Left<ContractVerdictFailure>>(
        evaluateContractVerdict(ok, safetyHit, witnessHit, expectedWitnessInvariant = "NeverNavigated", expectFaultLiveness = true),
      ).value,
    )
  }

  @Test
  fun `bundled StaleQuoteContract and SessionLogoutContract verify with structured TLC counterexample trace`() {
    val runner = TlcRunner.fromSystemProperty()
    val dir = Files.createTempDirectory("formal-circuit-catalogue-test")
    try {
      val spec = dir.resolve("CatalogueSpec.tla")
      spec.writeText(
        """
        ---- MODULE CatalogueSpec ----
        EXTENDS StaleQuoteContract, SessionLogoutContract, Naturals

        VARIABLES latestQuote, confirmedQuote, signedOut, hasToken

        Init ==
          /\ latestQuote = 100
          /\ confirmedQuote = 0
          /\ signedOut = FALSE
          /\ hasToken = TRUE

        PriceChange ==
          /\ latestQuote = 100
          /\ confirmedQuote = 0
          /\ latestQuote' = 105
          /\ UNCHANGED <<confirmedQuote, signedOut, hasToken>>

        SafeConfirm ==
          /\ confirmedQuote = 0
          /\ confirmedQuote' = latestQuote
          /\ UNCHANGED <<latestQuote, signedOut, hasToken>>

        StaleFaultConfirm ==
          /\ confirmedQuote = 0
          /\ latestQuote = 105
          /\ confirmedQuote' = 100
          /\ UNCHANGED <<latestQuote, signedOut, hasToken>>

        SignOut ==
          /\ ~signedOut
          /\ signedOut' = TRUE
          /\ hasToken' = FALSE
          /\ UNCHANGED <<latestQuote, confirmedQuote>>

        SafeNext == PriceChange \/ SafeConfirm \/ SignOut
        FaultNext == PriceChange \/ StaleFaultConfirm \/ SignOut

        Safety ==
          /\ NoStaleConfirmation(confirmedQuote, latestQuote, 0)
          /\ NoCredentialsAfterSignOut(signedOut, hasToken)

        WitnessNotSignedOut == ~signedOut
        ====
        """.trimIndent() + "\n",
      )

      val pristineCfg = dir.resolve("pristine.cfg").apply {
        writeText(
          """
          INIT Init
          NEXT SafeNext
          INVARIANT Safety
          """.trimIndent() + "\n",
        )
      }
      val faultCfg = dir.resolve("fault.cfg").apply {
        writeText(
          """
          INIT Init
          NEXT FaultNext
          INVARIANT Safety
          """.trimIndent() + "\n",
        )
      }
      val witnessCfg = dir.resolve("witness.cfg").apply {
        writeText(
          """
          INIT Init
          NEXT SafeNext
          INVARIANT WitnessNotSignedOut
          """.trimIndent() + "\n",
        )
      }

      val verified = assertIs<Either.Right<VerifiedContract>>(
        runner.verifyContract(
          pristineSpec = spec,
          pristineCfg = pristineCfg,
          faultSpec = spec,
          faultCfg = faultCfg,
          witnessSpec = spec,
          witnessCfg = witnessCfg,
          expectedFaultProperty = "Safety",
          expectedWitnessInvariant = "WitnessNotSignedOut",
          checkDeadlock = false,
        ),
      ).value

      val fault = assertIs<TlcResult.SafetyViolated>(verified.fault)
      assertTrue(fault.trace.size >= 3, "Expected at least 3 trace states, got ${fault.trace}")
      assertEquals(1, fault.trace.first().index)
      assertEquals("100", fault.trace.first().assignments["latestQuote"])
      assertEquals("100", fault.trace.last().assignments["confirmedQuote"])
      assertEquals("105", fault.trace.last().assignments["latestQuote"])
    } finally {
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun `parseCounterexampleTrace handles initial-state violations, multiline RHS, stuttering, and lassos`() {
    val initialOut = """
      Error: Invariant Safety is violated by the initial state:
      /\ signedOut = TRUE
      /\ hasToken = TRUE
      /\ payload =
         [a |-> 1, b |-> 2]
    """.trimIndent()
    val initTrace = TlcRunner.parseCounterexampleTrace(initialOut)
    assertEquals(1, initTrace.size)
    assertEquals("Initial predicate", initTrace[0].action)
    assertEquals("TRUE", initTrace[0].assignments["signedOut"])
    assertEquals("[a |-> 1, b |-> 2]", initTrace[0].assignments["payload"])

    val lassoOut = """
      State 1: <Initial predicate>
      /\ x = 0
      State 2: <Step line 10, col 1 of module Foo>
      /\ x = 1
      Back to state 1: <Initial predicate>
      State 3: Stuttering
    """.trimIndent()
    val lassoTrace = TlcRunner.parseCounterexampleTrace(lassoOut)
    assertEquals(2, lassoTrace.size)
    assertEquals("0", lassoTrace[0].assignments["x"])
    assertEquals("1", lassoTrace[1].assignments["x"])
  }
}
