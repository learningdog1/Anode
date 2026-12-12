package com.nodeseek.app.ui.fleet

import com.nodeseek.app.data.fleet.DomainRdapClient
import com.nodeseek.app.domain.fleet.DomainRdapResult
import com.nodeseek.app.domain.fleet.FleetAssetType
import com.nodeseek.app.domain.fleet.TlsCertificateInspectionResult
import com.nodeseek.app.domain.fleet.TlsCertificateInspector
import com.nodeseek.app.domain.fleet.VpsAssetRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Shared RDAP/TLS draft-merge and single-asset parallel inspection helper used by both
 * [MyServersViewModel] and [DomainAssetsViewModel] so domain/certificate logic stays in lockstep.
 */
internal object DomainAssetInspectionHelper {

    data class AssetInspectionOutcome(
        val rdapResult: DomainRdapResult? = null,
        val tlsResult: TlsCertificateInspectionResult? = null,
        val tlsFailureMessage: String? = null,
        val rdapOk: Boolean = false,
        val tlsOk: Boolean = false,
    )

    fun applyRdapToDraft(
        current: AssetEditorDraft,
        rdap: DomainRdapResult,
    ): Pair<AssetEditorDraft, String> {
        val registrar = rdap.registrarName?.trim().orEmpty()
        val isDifferentDomain = current.domainName.isNotBlank() &&
            !current.domainName.trim().equals(rdap.domainName, ignoreCase = true)
        val shouldUpdateDraftTlsHost = current.tlsHost.isBlank() ||
            current.tlsHost.trim().equals(current.domainName.trim(), ignoreCase = true)
        val shouldUpdateNickname = current.nickname.isBlank() ||
            (isDifferentDomain && current.nickname.trim().equals(current.domainName.trim(), ignoreCase = true))
        val nextRegistrar = when {
            registrar.isNotEmpty() -> registrar
            isDifferentDomain -> ""
            else -> current.registrarName
        }
        val nextProvider = when {
            registrar.isNotEmpty() -> registrar
            isDifferentDomain -> ""
            else -> current.providerName
        }
        val updatedDraft = current.copy(
            assetType = FleetAssetType.DOMAIN_CERT,
            domainName = rdap.domainName,
            nickname = if (shouldUpdateNickname) rdap.domainName else current.nickname,
            registrarName = nextRegistrar,
            providerName = nextProvider,
            expiryDateIso = rdap.expiryDateIso ?: current.expiryDateIso,
            domainCreatedIso = rdap.registrationDateIso ?: if (isDifferentDomain) null else current.domainCreatedIso,
            rdapSyncedAtEpochMillis = rdap.fetchedAtEpochMillis,
            rdapStatusTags = rdap.statuses,
            tlsHost = if (shouldUpdateDraftTlsHost) rdap.domainName else current.tlsHost,
            rdapSyncRevision = current.rdapSyncRevision + 1,
        )
        return updatedDraft to rdap.toSyncSummary()
    }

    fun applyTlsSuccessToDraft(
        current: AssetEditorDraft,
        tls: TlsCertificateInspectionResult,
    ): Pair<AssetEditorDraft, String> {
        val updatedDraft = current.copy(
            tlsHost = tls.host,
            tlsPort = tls.port.toString(),
            tlsExpiresAtEpochMillis = tls.notAfterEpochMillis,
            tlsIssuer = tls.issuer,
            tlsSubject = tls.subject,
            tlsCheckedAtEpochMillis = tls.checkedAtEpochMillis,
            tlsCheckError = resolveTlsCheckError(tls),
            tlsCheckRevision = current.tlsCheckRevision + 1,
        )
        val summaryMsg = buildString {
            if (tls.isExpired) {
                append(tls.formatExpiredNotice())
            } else {
                append("TLS 剩余 ${tls.daysRemaining} 天")
            }
            if (tls.issuer.isNotBlank()) append(" · ${tls.issuer}")
            append(" · 到期 ${tls.expiresDateIso}")
            if (!tls.isTrusted && !tls.isExpired) append(" (未受信任)")
        }
        return updatedDraft to summaryMsg
    }

    fun applyTlsFailureToDraft(
        current: AssetEditorDraft,
        cleanHost: String,
        cleanPort: Int,
        errorMessage: String,
        checkedAtEpochMillis: Long,
    ): AssetEditorDraft = current.copy(
        tlsHost = cleanHost,
        tlsPort = cleanPort.toString(),
        tlsCheckedAtEpochMillis = checkedAtEpochMillis,
        tlsCheckError = errorMessage,
        tlsCheckRevision = current.tlsCheckRevision + 1,
    )

    suspend fun inspectDomainAndTlsParallel(
        domain: String?,
        tlsTarget: Pair<String, Int>?,
        rdapClient: DomainRdapClient,
        tlsInspector: TlsCertificateInspector,
    ): AssetInspectionOutcome = coroutineScope {
        val rdapDeferred = domain?.let { targetDomain ->
            async {
                try {
                    rdapClient.lookupDomain(targetDomain)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }
        val tlsDeferred = tlsTarget?.let { (host, port) ->
            async {
                try {
                    tlsInspector.inspect(host, port)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
        }

        val rdapRes = rdapDeferred?.await()
        val tlsRes = tlsDeferred?.await()

        val rdapResult = rdapRes?.getOrNull()
        val tlsResult = tlsRes?.getOrNull()
        val tlsFailureMessage = tlsRes?.exceptionOrNull()?.let { err ->
            err.message ?: "HTTPS 证书检测失败"
        }

        AssetInspectionOutcome(
            rdapResult = rdapResult,
            tlsResult = tlsResult,
            tlsFailureMessage = tlsFailureMessage,
            rdapOk = rdapResult != null,
            tlsOk = tlsResult != null,
        )
    }

    fun applyInspectionOutcomeToAsset(
        latestAsset: VpsAssetRecord,
        outcome: AssetInspectionOutcome,
        nowMillis: Long,
    ): VpsAssetRecord {
        var updated = latestAsset
        outcome.rdapResult?.let { rdap ->
            val registrar = rdap.registrarName?.trim().orEmpty()
            updated = updated.copy(
                domainName = rdap.domainName,
                registrarName = registrar.ifBlank { updated.registrarName },
                providerName = registrar.ifBlank { updated.providerName },
                expiryDateIso = rdap.expiryDateIso ?: updated.expiryDateIso,
                domainCreatedIso = rdap.registrationDateIso ?: updated.domainCreatedIso,
                rdapSyncedAtEpochMillis = rdap.fetchedAtEpochMillis,
                rdapStatusTags = rdap.statuses,
            )
        }
        val tls = outcome.tlsResult
        if (tls != null) {
            updated = updated.copy(
                tlsHost = tls.host,
                tlsPort = tls.port,
                tlsExpiresAtEpochMillis = tls.notAfterEpochMillis,
                tlsIssuer = tls.issuer,
                tlsSubject = tls.subject,
                tlsCheckedAtEpochMillis = tls.checkedAtEpochMillis,
                tlsCheckError = resolveTlsCheckError(tls),
            )
        } else if (outcome.tlsFailureMessage != null) {
            updated = updated.copy(
                tlsCheckedAtEpochMillis = nowMillis,
                tlsCheckError = outcome.tlsFailureMessage,
            )
        }
        return updated
    }

    fun formatSingleAssetRefreshMessage(
        updated: VpsAssetRecord,
        outcome: AssetInspectionOutcome,
    ): String = when {
        outcome.rdapOk && outcome.tlsOk -> "已刷新「${updated.nickname}」RDAP 与 TLS 证书状态"
        outcome.rdapOk -> "已刷新「${updated.nickname}」RDAP 信息"
        outcome.tlsOk -> "已更新「${updated.nickname}」TLS 证书剩余天数"
        else -> "未能拉取「${updated.nickname}」的 RDAP/TLS 更新"
    }

    private fun resolveTlsCheckError(tls: TlsCertificateInspectionResult): String? = when {
        tls.isExpired -> tls.formatExpiredNotice()
        !tls.isTrusted -> tls.warningMessage ?: "证书未受系统信任"
        else -> null
    }
}
