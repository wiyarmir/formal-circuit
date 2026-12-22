package es.wiyarmir.circuit.tla

import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText

/** Bundled public TLA+ contracts shipped with `:formal-circuit-tla`. */
public object BundledTlaContracts {
  private const val RESOURCE_PREFIX = "es/wiyarmir/circuit/tla/contracts"

  /** Names of the bundled TLA+ contract modules (without `.tla` suffix). */
  public val moduleNames: List<String> = listOf(
    "CircuitPresenterContract",
    "SingleFlightContract",
    "StaleQuoteContract",
    "SessionLogoutContract",
  )

  /** Copies all bundled `.tla` contract modules into [targetDir]. */
  public fun stageTo(targetDir: Path) {
    Files.createDirectories(targetDir)
    val loader = BundledTlaContracts::class.java.classLoader
    for (name in moduleNames) {
      val resourcePath = "$RESOURCE_PREFIX/$name.tla"
      val content = requireNotNull(loader.getResourceAsStream(resourcePath)) {
        "Bundled TLA+ contract not found on classpath: $resourcePath"
      }.bufferedReader().use { it.readText() }
      targetDir.resolve("$name.tla").writeText(content)
    }
  }
}

/**
 * Passing 3-part contract verdict inspired by `@0no-co/react-tla`'s `consumerVerdict`:
 *
 * 1. [pristine]: the safe specification satisfied all declared invariants and properties.
 * 2. [fault]: the mutated/unguarded fault specification violated a property (proving the property is not vacuous).
 * 3. [witness]: the negated reachability invariant was violated (proving the target state is actually reachable).
 */
public data class VerifiedContract(
  public val pristine: TlcResult.Passed,
  public val fault: TlcResult,
  public val witness: TlcResult.SafetyViolated,
)

/** Reasons a 3-part contract verdict ([verifyContract]) can fail. */
public sealed interface ContractVerdictFailure {
  /** The pristine (safe) specification did not pass TLC. */
  public data class PristineFailed(public val result: TlcResult.Failed) : ContractVerdictFailure

  /** The fault (negative-control) specification passed or errored instead of violating a property. */
  public data class FaultNotCaught(public val result: TlcResult) : ContractVerdictFailure

  /** The reachability witness invariant was never violated, meaning the target state was unreachable. */
  public data class WitnessUnreachable(public val result: TlcResult) : ContractVerdictFailure
}

/**
 * Evaluates a 3-part contract verdict (`pristine` + `fault` + `witness`) in Arrow [Either] form.
 *
 * - [pristine] must be [TlcResult.Passed].
 * - [fault] must be a non-deadlock [TlcResult.SafetyViolated] matching [expectedFaultProperty], or a
 *   [TlcResult.LivenessViolated] when [expectFaultLiveness] is `true`.
 * - [witness] must be a non-deadlock [TlcResult.SafetyViolated] matching [expectedWitnessInvariant],
 *   proving the target state is reachable rather than deadlocked.
 */
public fun evaluateContractVerdict(
  pristine: TlcResult,
  fault: TlcResult,
  witness: TlcResult,
  expectedFaultProperty: String? = null,
  expectedWitnessInvariant: String,
  expectFaultLiveness: Boolean = false,
): Either<ContractVerdictFailure, VerifiedContract> = either {
  require((expectedFaultProperty != null) xor expectFaultLiveness) {
    "Specify either expectedFaultProperty or expectFaultLiveness=true, not both or neither"
  }
  require(expectedWitnessInvariant.isNotBlank()) { "expectedWitnessInvariant must not be blank" }
  val passed = pristine.toEither().mapLeft { ContractVerdictFailure.PristineFailed(it) }.bind()
  val faultCaught = when (fault) {
    is TlcResult.SafetyViolated ->
      !expectFaultLiveness &&
        fault.violatedProperty != "Deadlock" &&
        fault.violatedProperty == expectedFaultProperty

    is TlcResult.LivenessViolated -> expectFaultLiveness

    is TlcResult.Passed, is TlcResult.Error -> false
  }
  ensure(faultCaught) { ContractVerdictFailure.FaultNotCaught(fault) }

  val witnessReached = witness is TlcResult.SafetyViolated &&
    witness.violatedProperty != "Deadlock" &&
    witness.violatedProperty == expectedWitnessInvariant
  ensure(witnessReached) { ContractVerdictFailure.WitnessUnreachable(witness) }

  VerifiedContract(passed, fault, witness)
}

/**
 * Runs TLC on [pristine], [fault], and [witness] configurations and evaluates the 3-part contract verdict.
 */
public fun TlcRunner.verifyContract(
  pristineSpec: Path,
  pristineCfg: Path,
  faultSpec: Path,
  faultCfg: Path,
  witnessSpec: Path = pristineSpec,
  witnessCfg: Path,
  checkDeadlock: Boolean = true,
  expectedFaultProperty: String? = null,
  expectedWitnessInvariant: String,
  expectFaultLiveness: Boolean = false,
): Either<ContractVerdictFailure, VerifiedContract> {
  require((expectedFaultProperty != null) xor expectFaultLiveness) {
    "Specify either expectedFaultProperty or expectFaultLiveness=true, not both or neither"
  }
  require(expectedWitnessInvariant.isNotBlank()) { "expectedWitnessInvariant must not be blank" }
  return evaluateContractVerdict(
    pristine = check(pristineSpec, pristineCfg, checkDeadlock = checkDeadlock),
    fault = check(faultSpec, faultCfg, checkDeadlock = checkDeadlock),
    witness = check(witnessSpec, witnessCfg, checkDeadlock = checkDeadlock),
    expectedFaultProperty = expectedFaultProperty,
    expectedWitnessInvariant = expectedWitnessInvariant,
    expectFaultLiveness = expectFaultLiveness,
  )
}
