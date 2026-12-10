package org.thisisthepy.python.multiplatform.packpack.deploy.resource

/**
 * ResourceHub deploy client: `deploy <package> resource` (`docs/SPEC.md` *Package deployment*, #158). The
 * token is `PPP_RESOURCEHUB_TOKEN`.
 */
class ResourceHubAPI(
    env: (String) -> String? = System::getenv,
) : ResourceAPI("ResourceHub", TOKEN_VARIABLE, env) {
    companion object {
        const val TOKEN_VARIABLE = "PPP_RESOURCEHUB_TOKEN"
    }
}
