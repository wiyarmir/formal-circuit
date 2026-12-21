package es.wiyarmir.circuit.tla

import arrow.core.Either
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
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
      assertIs<Either.Left<ContractVerdictFailure>>(evaluateContractVerdict(ok, deadlock, witnessHit)).value,
    )
    assertIs<ContractVerdictFailure.WitnessUnreachable>(
      assertIs<Either.Left<ContractVerdictFailure>>(evaluateContractVerdict(ok, safetyHit, deadlock)).value,
    )
    assertIs<ContractVerdictFailure.PristineFailed>(
      assertIs<Either.Left<ContractVerdictFailure>>(evaluateContractVerdict(safetyHit, safetyHit, witnessHit)).value,
    )
  }
}
