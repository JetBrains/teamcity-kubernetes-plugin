package jetbrains.buildServer.clouds.kubernetes.auth

import io.fabric8.kubernetes.client.ConfigBuilder
import jetbrains.buildServer.clouds.CloudConstants
import jetbrains.buildServer.clouds.kubernetes.KubeParametersConstants
import jetbrains.buildServer.clouds.kubernetes.ParametersKubeApiConnection
import jetbrains.buildServer.serverSide.impl.BaseServerTestCase
import jetbrains.buildServer.serverSide.oauth.OAuthConstants
import jetbrains.buildServer.util.SystemTimeService
import jetbrains.buildServer.util.TestFor
import org.assertj.core.api.BDDAssertions.then
import org.testng.Assert
import org.testng.annotations.AfterMethod
import org.testng.annotations.BeforeMethod
import org.testng.annotations.Test
import java.net.URI
import java.util.*

class EKSAuthStrategyTest : BaseServerTestCase() {
    private lateinit var strategy: EKSAuthStrategy

    @BeforeMethod
    override fun setUp() {
        super.setUp()
        strategy = EKSAuthStrategy(SystemTimeService(), myProjectManager)
    }

    @AfterMethod(alwaysRun = true)
    override fun tearDown() {
        RefreshableStrategy.invalidateAll()
        super.tearDown()
    }

    @Test
    fun testIsLocalEksAvailable(){
        Assert.assertFalse(isLocalEksAvailable())
    }

    @Test
    fun testIsLocalEksAvailableWhenEnabled(){
        setInternalProperty(EKSAuthStrategy.ENABLE_LOCAL_AWS_ACCOUNT, "true")
        Assert.assertTrue(isLocalEksAvailable())
    }

    @Test
    fun testIsLocalEksAvailableWhenCloudProfileWithItIsAvailable(){
        myProject.addFeature(
            CloudConstants.CLOUD_PROFILE_FEATURE_TYPE,
            mapOf(KubeParametersConstants.AUTH_STRATEGY to strategy.id,
                KubeParametersConstants.EKS_USE_INSTANCE_PROFILE to "true")
        );
        Assert.assertTrue(isLocalEksAvailable())
    }

    @Test
    fun testIsLocalEksAvailableWhenConnectionWithItIsAvailable(){
        myProject.addFeature(
            OAuthConstants.FEATURE_TYPE,
            mapOf(KubeParametersConstants.AUTH_STRATEGY to strategy.id,
                KubeParametersConstants.EKS_USE_INSTANCE_PROFILE to "true")
        );
        Assert.assertTrue(isLocalEksAvailable())
    }

    @Test
    @TestFor(issues = ["TW-99967"])
    fun testGeneratedTokenExpirationIsCountedFromSigningTime() {
        // no token is cached, so one is generated. With access keys it is signed locally, AWS is not called
        val token = strategy.apply(ConfigBuilder(), ParametersKubeApiConnection(accessKeysParameters())).oauthToken

        then(token).startsWith(TOKEN_PREFIX)
        // 60 is what `aws eks get-token` sends. An expiration taken before the signing time gives 0 or less, and EKS answers 401 to a negative value
        then(presignedUrlParameters(token)).containsEntry("X-Amz-Expires", "60")
    }

    @Test
    @TestFor(issues = ["TW-99967"])
    fun testGeneratedTokenExpirationIsTakenFromInternalProperty() {
        setInternalProperty("${EKSAuthStrategy.PRESIGNED_URL_EXPIRATION}.seconds", "0")

        val token = strategy.apply(ConfigBuilder(), ParametersKubeApiConnection(accessKeysParameters())).oauthToken

        then(presignedUrlParameters(token)).containsEntry("X-Amz-Expires", "0")
    }

    private fun isLocalEksAvailable(): Boolean {
        val map = mutableMapOf<String, Any>()
        strategy.fillAdditionalSettings(map, myProject.projectId, true)

        return map[KubeParametersConstants.EKS_USE_INSTANCE_PROFILE_ENABLED].toString().toBoolean()
    }

    /**
     * The token is the pre-signed STS GetCallerIdentity URL, base64url-encoded behind a fixed prefix
     */
    private fun presignedUrlParameters(token: String): Map<String, String> {
        val presignedUrl = Base64.getUrlDecoder().decode(token.removePrefix(TOKEN_PREFIX)).decodeToString()
        return URI(presignedUrl).rawQuery.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
    }

    private fun accessKeysParameters() = mutableMapOf(
        KubeParametersConstants.AUTH_STRATEGY to strategy.id,
        KubeParametersConstants.API_SERVER_URL to "https://example.eks.amazonaws.com",
        KubeParametersConstants.EKS_CLUSTER_NAME to CLUSTER_NAME,
        KubeParametersConstants.EKS_ACCESS_ID to ACCESS_ID,
        KubeAuthStrategy.SECURE_PREFIX + KubeParametersConstants.EKS_SECRET_KEY to "secret-key"
    )

    companion object {
        private const val TOKEN_PREFIX = "k8s-aws-v1."
        private const val CLUSTER_NAME = "test-cluster"
        private const val ACCESS_ID = "test-access-id"
    }
}
