package com.beekeep.app.cloud

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.functions.functions
import io.ktor.client.call.body
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal enum class TrustedDeviceApiFailureKind {
    AUTH_REJECTED,
    NETWORK,
    OTHER
}

internal sealed interface TrustedDeviceApiResult<out T> {
    data class Success<T>(val value: T) : TrustedDeviceApiResult<T>
    data class Failure(
        val message: String,
        val kind: TrustedDeviceApiFailureKind = TrustedDeviceApiFailureKind.OTHER
    ) : TrustedDeviceApiResult<Nothing>
}

@Serializable
internal data class TrustedDeviceRequestRow(
    @SerialName("request_id") val requestId: String? = null,
    @SerialName("request_status") val requestStatus: String? = null,
    @SerialName("request_mode") val requestMode: String? = null,
    @SerialName("device_label") val deviceLabel: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("challenge_verified_at") val challengeVerifiedAt: String? = null,
    @SerialName("approval_method") val approvalMethod: String? = null
)

@Serializable
internal data class TrustedDeviceFunctionResponse(
    val success: Boolean = false,
    val error: String? = null,
    val request: List<TrustedDeviceRequestRow>? = null,
    val status: String? = null,
    val trusted: Boolean? = null
)

/**
 * Small authenticated API for the email-code one-session handover.
 * The initial request is tied to a password/Google session; the server rebinds it
 * to the fresh email-OTP session only after Supabase verifies the code.
 */
internal class TrustedDeviceAccessApi(
    private val supabase: SupabaseClient
) {
    suspend fun currentSessionTrusted(): TrustedDeviceApiResult<Boolean> = call {
        invoke("access").trusted == true
    }

    suspend fun begin(deviceLabel: String): TrustedDeviceApiResult<TrustedDeviceRequestRow> = call {
        val response = invoke(
            action = "begin",
            args = buildJsonObject { put("device_label", deviceLabel.take(80)) }
        )
        response.request?.singleOrNull()
            ?: error("BeeKeep didn't return a phone approval request. Try again.")
    }

    suspend fun requestStatus(): TrustedDeviceApiResult<TrustedDeviceRequestRow?> = call {
        invoke("status").request?.singleOrNull()
    }

    suspend fun finalize(requestId: String): TrustedDeviceApiResult<String> = call {
        requireApprovedStatus(
            invoke(
                action = "finalize",
                args = buildJsonObject { put("request_id", requestId) }
            )
        )
    }

    /** Verify the email-backed request and finish the phone handover in one server call. */
    suspend fun complete(requestId: String): TrustedDeviceApiResult<String> = call {
        requireApprovedStatus(
            invoke(
                action = "complete",
                args = buildJsonObject { put("request_id", requestId) }
            )
        )
    }

    private fun requireApprovedStatus(response: TrustedDeviceFunctionResponse): String =
        response.status?.takeIf { it == "approved" }
            ?: error("BeeKeep hasn't finished securing this phone yet. Retry.")

    private suspend fun invoke(
        action: String,
        args: JsonObject = buildJsonObject {}
    ): TrustedDeviceFunctionResponse {
        val body = buildJsonObject {
            put("action", action)
            args.forEach { (key, value) -> put(key, value) }
        }
        val response = supabase.functions.invoke(
            function = FUNCTION_NAME,
            body = body
        ).body<TrustedDeviceFunctionResponse>()
        if (!response.success) {
            throw IllegalStateException(
                response.error?.takeIf { it.isNotBlank() }
                    ?: "BeeKeep couldn't complete the phone handover. Try again."
            )
        }
        return response
    }

    private suspend fun <T> call(operation: suspend () -> T): TrustedDeviceApiResult<T> =
        try {
            TrustedDeviceApiResult.Success(operation())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            TrustedDeviceApiResult.Failure(
                message = TrustedDeviceErrorMessages.from(error).take(MAX_ERROR_LENGTH),
                kind = TrustedDeviceErrorMessages.failureKind(error)
            )
        }

    private companion object {
        const val FUNCTION_NAME = "beekeep-device-access"
        const val MAX_ERROR_LENGTH = 220
    }
}
