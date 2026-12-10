package org.thisisthepy.python.multiplatform.packpack.deploy.weight

/**
 * BrainWave deploy client: `deploy <package> weight` (`docs/SPEC.md` *Package deployment*, #158). The token
 * is `PPP_BRAINWAVE_TOKEN`.
 */
class BrainWaveAPI(
    env: (String) -> String? = System::getenv,
) : WeightAPI("BrainWave", TOKEN_VARIABLE, env) {
    companion object {
        const val TOKEN_VARIABLE = "PPP_BRAINWAVE_TOKEN"
    }
}
