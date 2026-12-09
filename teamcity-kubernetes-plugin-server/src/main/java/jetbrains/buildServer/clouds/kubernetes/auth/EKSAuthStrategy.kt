package jetbrains.buildServer.clouds.kubernetes.auth

import com.intellij.openapi.util.Pair
import jetbrains.buildServer.clouds.CloudConstants
import jetbrains.buildServer.clouds.kubernetes.KubeCloudException
import jetbrains.buildServer.clouds.kubernetes.KubeParametersConstants
import jetbrains.buildServer.clouds.kubernetes.KubeParametersConstants.*
import jetbrains.buildServer.clouds.kubernetes.auth.KubeAuthStrategy.*
import jetbrains.buildServer.clouds.kubernetes.connector.KubeApiConnection
import jetbrains.buildServer.serverSide.*
import jetbrains.buildServer.serverSide.oauth.OAuthConstants
import jetbrains.buildServer.util.TimeService
import org.apache.commons.lang.CharSet
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.auth.signer.Aws4Signer
import software.amazon.awssdk.auth.signer.params.Aws4PresignerParams
import software.amazon.awssdk.http.SdkHttpFullRequest
import software.amazon.awssdk.http.SdkHttpMethod
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.sts.StsClient
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest
import java.net.URI
import java.net.URISyntaxException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.*
import java.util.concurrent.TimeUnit

class EKSAuthStrategy(myTimeService: TimeService, private val projectManager: ProjectManager) : RefreshableStrategy<EKSData>(myTimeService) {

    override fun retrieveNewToken(dataHolder: EKSData): Pair<String, Long>? {
        val credentials = getAwsCredentialProvider(dataHolder)
        val tokenService = StsClient.builder()
            .region(Region.EU_WEST_1)
            .credentialsProvider(credentials)
            .build()

        val token = generateToken(dataHolder.clusterName, tokenService, credentials, "https", "sts.eu-west-1.amazonaws.com")
        return Pair(token, 60 * 15) // expire time = 15 minutes
    }

    override fun createKey(dataHolder: EKSData): Pair<String, String> {
        if (dataHolder.useInstanceProfile) {
            return Pair.create("instance-profile", dataHolder.clusterName)
        } else {
            return Pair.create(dataHolder.accessId, dataHolder.clusterName)
        }
    }

    private fun getAwsCredentialProvider(dataHolder: EKSData): AwsCredentialsProvider {
        val baseCreds = if (dataHolder.useInstanceProfile) {
            InstanceProfileCredentialsProvider.create()
        } else {
            StaticCredentialsProvider.create(AwsBasicCredentials.create(dataHolder.accessId, dataHolder.secretKey))
        }

        return if (!dataHolder.iamRoleArn.isNullOrEmpty()) {
            val stsClient1 = StsClient.builder()
                .region(Region.EU_WEST_1)
                .credentialsProvider(baseCreds)
                .build()
            val assumeRoleRequest = AssumeRoleRequest.builder()
                .roleArn(dataHolder.iamRoleArn)
                .roleSessionName("teamcity-kubernetes-plugin-session")
                .durationSeconds(60 * 15)
                .build()
            StsAssumeRoleCredentialsProvider.builder()
                .stsClient(stsClient1)
                .refreshRequest(assumeRoleRequest)
                .build()
        } else {
            baseCreds
        }
    }

    @Throws(URISyntaxException::class)
    private fun generateToken(
        clusterName: String,
        awsSecurityTokenServiceClient: StsClient,
        credentialsProvider: AwsCredentialsProvider,
        scheme: String,
        host: String
    ): String {
        try {
            val uri = URI(scheme, host, "/", null)
            val requestToSign = SdkHttpFullRequest
                .builder()
                .method(SdkHttpMethod.GET)
                .uri(uri)
                .appendHeader("x-k8s-aws-id", clusterName)
                .appendRawQueryParameter("Action", "GetCallerIdentity")
                .appendRawQueryParameter("Version", "2011-06-15")
                .build();

            //TW-99967 The signing time is taken after the credentials are resolved, so that the IMDS and STS calls do not age X-Amz-Date.
            //The expiration is counted from the same instant. Counted from an earlier reading it can precede the signing time,
            //and EKS answers 401 to the negative X-Amz-Expires this gives. The default of 60 seconds is what `aws eks get-token` sends;
            //it is not the token lifetime, EKS accepts a token for 15 minutes after X-Amz-Date
            val awsCredentials = credentialsProvider.resolveCredentials()
            val signingTime = Instant.now()

            val presignerParams = Aws4PresignerParams.builder()
                .awsCredentials(awsCredentials)
                .signingRegion(Region.EU_WEST_1)
                .signingName("sts")
                .signingClockOverride(Clock.fixed(signingTime, ZoneId.of("UTC")))
                .expirationTime(signingTime.plusMillis(getPresignedUrlExpirationMillis()))
                .build();

            val signedRequest = Aws4Signer.create().presign(requestToSign, presignerParams)

            val encodedUrl = Base64.getUrlEncoder().withoutPadding().encodeToString(signedRequest.uri.toString().encodeToByteArray())
            return ("k8s-aws-v1." + encodedUrl)
        } catch (e: URISyntaxException) {
            e.printStackTrace()
            throw e
        }

    }

    override fun createData(connection: KubeApiConnection): EKSData {
        val useInstanceProfile = (connection.getCustomParameter(EKS_USE_INSTANCE_PROFILE) ?: "false").toBoolean()
        if (useInstanceProfile && !isInstanceProfileEnabled()) {
            LOG.info { "$INSTANCE_PROFILE_DISABLED_MESSAGE To enable it, set the $ENABLE_LOCAL_AWS_ACCOUNT internal property to true." }
            throw KubeCloudException("$INSTANCE_PROFILE_DISABLED_MESSAGE Refer to teamcity-clouds.log for details.")
        }
        var accessId: String? = null
        var secretKey: String? = null
        if (!useInstanceProfile) {
            accessId = connection.getCustomParameter(EKS_ACCESS_ID) ?: throw KubeCloudException("Access ID is empty for connection to " + connection.apiServerUrl)
            secretKey =
                connection.getCustomParameter(SECURE_PREFIX + EKS_SECRET_KEY) ?: throw KubeCloudException("Secret key is empty for connection to " + connection.apiServerUrl)
        }
        val iamRoleArn: String? = connection.getCustomParameter(EKS_IAM_ROLE_ARN)
        val clusterName = connection.getCustomParameter(EKS_CLUSTER_NAME) ?: throw KubeCloudException("Cluster name is empty for connection to " + connection.apiServerUrl)

        return EKSData(useInstanceProfile, accessId, secretKey, iamRoleArn, clusterName)
    }

    override fun getId() = "eks"

    override fun getDisplayName() = "Amazon EKS"

    override fun getDescription() = null

    override fun process(props: MutableMap<String, String>): MutableCollection<InvalidProperty> {
        val retval = arrayListOf<InvalidProperty>();
        if (props[EKS_CLUSTER_NAME].isNullOrEmpty()) {
            retval.add(InvalidProperty(EKS_CLUSTER_NAME, "Cluster name is required"))
        }

        if (props[EKS_USE_INSTANCE_PROFILE].toBoolean()) {
            if (!isInstanceProfileEnabled()) {
                retval.add(InvalidProperty(EKS_USE_INSTANCE_PROFILE, INSTANCE_PROFILE_DISABLED_MESSAGE))
            }
        } else {
            if (props[EKS_ACCESS_ID].isNullOrEmpty()) {
                retval.add(InvalidProperty(EKS_ACCESS_ID, "Access ID is required if instance profile is not used"))
            }
            if (props[SECURE_PREFIX + EKS_SECRET_KEY].isNullOrEmpty()) {
                retval.add(InvalidProperty(EKS_SECRET_KEY, "Secret Key is required if instance profile is not used"))
            }
        }
        return retval;
    }

    override fun fillAdditionalSettings(mv: MutableMap<String, Any>, projectId: String, isAvailable: Boolean) {
        mv.put(EKS_USE_INSTANCE_PROFILE_ENABLED, isEksLocalAvailable(projectId))
    }

    private fun isInstanceProfileEnabled() = TeamCityProperties.getBoolean(ENABLE_LOCAL_AWS_ACCOUNT)

    private fun getPresignedUrlExpirationMillis() = TeamCityProperties.getIntervalMilliseconds(PRESIGNED_URL_EXPIRATION, TimeUnit.SECONDS.toMillis(60))

    private fun isEksLocalAvailable(projectId: String): Boolean {
        if (isInstanceProfileEnabled()) {
            return true
        }
        val project = projectManager.findProjectById(projectId)
        if (project == null) {
            return false
        }

        return isAuthStrategyUsed(project)
    }

    private fun isAuthStrategyUsed(project: SProject): Boolean {
        //TW-91106 The local instance profile strategy is disabled by default. The checkbox stays visible where a project already uses it,
        //so that the form keeps the saved value and shows the error from process() instead of silently switching to access keys
        return (
                project.getOwnFeaturesOfType(CloudConstants.CLOUD_PROFILE_FEATURE_TYPE) +
                        project.getOwnFeaturesOfType(OAuthConstants.FEATURE_TYPE))
            .filter { features: SProjectFeatureDescriptor -> id == features.parameters[AUTH_STRATEGY] }
            .any { features -> features.parameters[KubeParametersConstants.EKS_USE_INSTANCE_PROFILE].toBoolean() }
    }


    companion object {
        const val ENABLE_LOCAL_AWS_ACCOUNT = "teamcity.kubernetes.localAwsAccount.enable"
        const val PRESIGNED_URL_EXPIRATION = "teamcity.kubernetes.eks.presignedUrlExpiration"
        const val INSTANCE_PROFILE_DISABLED_MESSAGE = "Using the server instance profile for Amazon EKS is disabled on this server."
    }
}

data class EKSData(
    val useInstanceProfile: Boolean,
    val accessId: String?,
    val secretKey: String?,
    val iamRoleArn: String?,
    val clusterName: String
)
